#include "feature_extractor.h"

#include <cmath>
#include <sys/stat.h>

#include <algorithm>
#include <cstdio>
#include <opencv2/features2d.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

namespace os {

namespace {
class SiftExtractor : public FeatureExtractor {
 public:
  SiftExtractor(int maxFeatures, double contrast)
      // A low contrast threshold keeps features on dim walls and ceilings,
      // where the IMU prior then does the rest.
      : sift_(cv::SIFT::create(maxFeatures, 3, contrast, 10, 1.6)) {}

  void detect(const cv::Mat& gray, std::vector<cv::KeyPoint>& kps, cv::Mat& desc) override {
    sift_->detectAndCompute(gray, cv::noArray(), kps, desc);
    for (int r = 0; r < desc.rows; ++r) {
      float* d = desc.ptr<float>(r);
      double l1 = 0;
      for (int c = 0; c < desc.cols; ++c) l1 += std::abs(d[c]);
      if (l1 <= 0) continue;
      for (int c = 0; c < desc.cols; ++c) d[c] = (float)std::sqrt(std::abs(d[c]) / l1);
    }
  }
  const char* name() const override { return "sift"; }

 private:
  cv::Ptr<cv::SIFT> sift_;
};
}  // namespace

std::unique_ptr<FeatureExtractor> createSiftExtractor(int maxFeatures, double contrastThreshold) {
  return std::make_unique<SiftExtractor>(maxFeatures, contrastThreshold);
}

namespace {

constexpr uint32_t kFeatMagic = 0x3146534F;  // "OSF1"
constexpr int kMaxFeatures = 1800;

struct FeatHeader {
  uint32_t magic;
  int32_t width, height;
  double regScale;
  int64_t fileSize, fileMtime;
  int32_t count, dims;
};

bool statFile(const std::string& path, int64_t& size, int64_t& mtime) {
  struct stat st {};
  if (::stat(path.c_str(), &st) != 0) return false;
  size = st.st_size;
  mtime = (int64_t)st.st_mtime;
  return true;
}

bool readCache(const std::string& path, const FeatHeader& want, FrameFeatures& out) {
  FILE* f = std::fopen(path.c_str(), "rb");
  if (!f) return false;
  FeatHeader h{};
  bool ok = std::fread(&h, sizeof h, 1, f) == 1 && h.magic == want.magic && h.width == want.width &&
            h.height == want.height && std::abs(h.regScale - want.regScale) < 1e-9 &&
            h.fileSize == want.fileSize && h.fileMtime == want.fileMtime && h.dims == 128 && h.count >= 0 &&
            h.count < 100000;
  if (ok) {
    out.pts.resize(h.count);
    std::vector<uint8_t> q((size_t)h.count * h.dims);
    ok = std::fread(out.pts.data(), sizeof(cv::Point2f), h.count, f) == (size_t)h.count &&
         std::fread(q.data(), 1, q.size(), f) == q.size();
    if (ok) {
      out.desc.create(h.count, h.dims, CV_32F);
      for (int r = 0; r < h.count; ++r)
        for (int c = 0; c < h.dims; ++c) out.desc.at<float>(r, c) = q[(size_t)r * h.dims + c] / 255.0f;
    }
  }
  std::fclose(f);
  return ok;
}

void writeCache(const std::string& path, FeatHeader h, const FrameFeatures& ff) {
  h.count = (int32_t)ff.pts.size();
  h.dims = ff.desc.cols ? ff.desc.cols : 128;
  std::string tmp = path + ".tmp";
  FILE* f = std::fopen(tmp.c_str(), "wb");
  if (!f) return;
  std::vector<uint8_t> q((size_t)h.count * h.dims);
  for (int r = 0; r < h.count; ++r)
    for (int c = 0; c < h.dims; ++c)
      q[(size_t)r * h.dims + c] = (uint8_t)std::lround(std::clamp(ff.desc.at<float>(r, c), 0.f, 1.f) * 255);
  bool ok = std::fwrite(&h, sizeof h, 1, f) == 1 &&
            std::fwrite(ff.pts.data(), sizeof(cv::Point2f), ff.pts.size(), f) == ff.pts.size() &&
            std::fwrite(q.data(), 1, q.size(), f) == q.size();
  std::fclose(f);
  if (ok) std::rename(tmp.c_str(), path.c_str());
  else std::remove(tmp.c_str());
}

}  // namespace

bool frameFeatures(const std::string& framePath, cv::Size fullSize, double regScale, FrameFeatures& out,
                   bool useCache) {
  FeatHeader want{kFeatMagic, fullSize.width, fullSize.height, regScale, 0, 0, 0, 128};
  const std::string cachePath = framePath + ".feat";
  bool haveStat = statFile(framePath, want.fileSize, want.fileMtime);
  if (!haveStat) return false;
  if (useCache && readCache(cachePath, want, out)) return true;

  int flag = cv::IMREAD_GRAYSCALE, factor = 1;
  if (regScale <= 0.125) { flag = cv::IMREAD_REDUCED_GRAYSCALE_8; factor = 8; }
  else if (regScale <= 0.25) { flag = cv::IMREAD_REDUCED_GRAYSCALE_4; factor = 4; }
  else if (regScale <= 0.5) { flag = cv::IMREAD_REDUCED_GRAYSCALE_2; factor = 2; }
  cv::Mat gray = cv::imread(framePath, flag);
  if (gray.empty()) return false;
  cv::Size want2((int)std::lround(fullSize.width * regScale), (int)std::lround(fullSize.height * regScale));
  if (gray.size() != want2) {
    cv::Mat r;
    cv::resize(gray, r, want2, 0, 0, regScale < 1.0 / factor ? cv::INTER_AREA : cv::INTER_LINEAR);
    gray = r;
  }
  thread_local std::unique_ptr<FeatureExtractor> normal, sensitive;
  if (!normal) normal = createSiftExtractor(kMaxFeatures);
  std::vector<cv::KeyPoint> kps;
  cv::Mat desc;
  normal->detect(gray, kps, desc);
  if (kps.size() < 400) {
    // Low texture (sky, ceilings): look again for faint structure.
    if (!sensitive) sensitive = createSiftExtractor(kMaxFeatures, 0.004);
    sensitive->detect(gray, kps, desc);
  }
  out.pts.clear();
  out.pts.reserve(kps.size());
  for (const auto& kp : kps)
    out.pts.emplace_back((float)((kp.pt.x + 0.5) / regScale - 0.5), (float)((kp.pt.y + 0.5) / regScale - 0.5));
  out.desc = desc;
  if (useCache) {
    writeCache(cachePath, want, out);
    // Read back through the cache's quantisation so cached and fresh runs agree exactly.
    FrameFeatures again;
    if (readCache(cachePath, want, again)) out = std::move(again);
  }
  return true;
}

}  // namespace os
