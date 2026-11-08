#include "session.h"

#include <fstream>
#include <json.hpp>
#include <sstream>

namespace os {

using nlohmann::json;

static Quat quatFrom(const json& a) {
  if (!a.is_array() || a.size() != 4) throw std::runtime_error("quaternion must be [w, x, y, z]");
  return Quat(a[0].get<double>(), a[1].get<double>(), a[2].get<double>(), a[3].get<double>()).normalized();
}

bool loadSession(const std::string& dir, Session& s, std::string& err) {
  s = Session();
  s.dir = dir;
  std::ifstream in(dir + "/session.json");
  if (!in) {
    err = "cannot open " + dir + "/session.json";
    return false;
  }
  try {
    json j = json::parse(in);
    s.id = j.value("id", "");
    s.created = j.value("created", "");
    s.app_version = j.value("app_version", "");
    if (j.contains("device")) {
      const json& d = j["device"];
      s.platform = d.value("platform", "");
      s.make = d.value("make", "");
      s.model = d.value("model", "");
      s.simulated = d.value("simulated", false);
    }
    const json& c = j.at("camera");
    s.width = c.at("image_width").get<int>();
    s.height = c.at("image_height").get<int>();
    s.focal_px = c.at("focal_px").get<double>();
    s.cx = c.value("cx", -1.0);
    s.cy = c.value("cy", -1.0);
    s.focal_mm = c.value("focal_mm", 0.0);
    s.focal_35mm = c.value("focal_35mm", 0.0);
    if (j.contains("plan")) {
      const json& p = j["plan"];
      s.plan_hfov = p.value("hfov_deg", 0.0);
      s.plan_vfov = p.value("vfov_deg", 0.0);
      s.plan_overlap = p.value("overlap", 0.3);
      s.plan_zenith = p.value("zenith_shots", 1);
      s.plan_nadir = p.value("nadir_shots", 1);
      s.plan_version = p.value("version", 1);
    }
    s.exposure_lock = j.value("exposure_lock", false);
    if (j.contains("north_heading_of_y_deg") && !j["north_heading_of_y_deg"].is_null()) {
      s.has_heading = true;
      s.north_heading_of_y_deg = j["north_heading_of_y_deg"].get<double>();
    }
    if (j.contains("location") && j["location"].is_object()) {
      s.has_location = true;
      s.lat = j["location"].value("lat", 0.0);
      s.lon = j["location"].value("lon", 0.0);
      s.alt = j["location"].value("alt", 0.0);
    }
    const json* gt = nullptr;
    if (j.contains("ground_truth") && j["ground_truth"].contains("q")) gt = &j["ground_truth"]["q"];
    int idx = 0;
    for (const json& f : j.at("frames")) {
      FrameInfo fi;
      fi.file = f.at("file").get<std::string>();
      fi.target = f.value("target", -1);
      fi.t_ns = f.value("t_ns", (int64_t)0);
      fi.q = quatFrom(f.at("q"));
      fi.exposure_s = f.value("exposure_s", 0.0);
      fi.iso = f.value("iso", 0.0);
      fi.captured = f.value("captured", "");
      if (gt && idx < (int)gt->size()) {
        fi.has_gt = true;
        fi.q_gt = quatFrom((*gt)[idx]);
      }
      s.frames.push_back(fi);
      ++idx;
    }
  } catch (const std::exception& e) {
    err = std::string("session.json: ") + e.what();
    return false;
  }
  if (s.width <= 0 || s.height <= 0 || s.focal_px <= 0) {
    err = "session.json: camera size and focal_px must be positive";
    return false;
  }
  return true;
}

bool saveSession(const Session& s, const std::string& dir, std::string& err) {
  json j;
  j["version"] = 1;
  j["id"] = s.id;
  j["created"] = s.created;
  j["app_version"] = s.app_version;
  j["device"] = {{"platform", s.platform}, {"make", s.make}, {"model", s.model}, {"simulated", s.simulated}};
  json cam = {{"image_width", s.width}, {"image_height", s.height}, {"focal_px", s.focal_px}};
  if (s.cx >= 0) cam["cx"] = s.cx;
  if (s.cy >= 0) cam["cy"] = s.cy;
  if (s.focal_mm > 0) cam["focal_mm"] = s.focal_mm;
  if (s.focal_35mm > 0) cam["focal_35mm"] = s.focal_35mm;
  j["camera"] = cam;
  j["plan"] = {{"hfov_deg", s.plan_hfov}, {"vfov_deg", s.plan_vfov}, {"overlap", s.plan_overlap},
               {"zenith_shots", s.plan_zenith}, {"nadir_shots", s.plan_nadir}, {"version", s.plan_version}};
  j["exposure_lock"] = s.exposure_lock;
  if (s.has_heading) j["north_heading_of_y_deg"] = s.north_heading_of_y_deg;
  if (s.has_location) j["location"] = {{"lat", s.lat}, {"lon", s.lon}, {"alt", s.alt}};
  json frames = json::array(), gt = json::array();
  bool anyGt = false;
  for (const FrameInfo& f : s.frames) {
    json jf = {{"file", f.file}, {"target", f.target}, {"t_ns", f.t_ns},
               {"q", {f.q.w(), f.q.x(), f.q.y(), f.q.z()}}};
    if (f.exposure_s > 0) jf["exposure_s"] = f.exposure_s;
    if (f.iso > 0) jf["iso"] = f.iso;
    if (!f.captured.empty()) jf["captured"] = f.captured;
    frames.push_back(jf);
    gt.push_back({f.q_gt.w(), f.q_gt.x(), f.q_gt.y(), f.q_gt.z()});
    anyGt |= f.has_gt;
  }
  j["frames"] = frames;
  if (anyGt) j["ground_truth"] = {{"q", gt}};
  std::ofstream out(dir + "/session.json");
  if (!out) {
    err = "cannot write " + dir + "/session.json";
    return false;
  }
  out << j.dump(1) << "\n";
  return true;
}

}  // namespace os
