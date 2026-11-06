#include "features.h"

#include <cmath>
#include <opencv2/features2d.hpp>

namespace os {

namespace {
class SiftExtractor : public FeatureExtractor {
 public:
  explicit SiftExtractor(int maxFeatures)
      // A low contrast threshold keeps features on dim walls and ceilings,
      // where the IMU prior then does the rest.
      : sift_(cv::SIFT::create(maxFeatures, 3, 0.02, 10, 1.6)) {}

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

std::unique_ptr<FeatureExtractor> createSiftExtractor(int maxFeatures) {
  return std::make_unique<SiftExtractor>(maxFeatures);
}

}  // namespace os
