// Feature extraction behind one interface, so learned features (XFeat, ALIKED
// via ONNX Runtime) can replace SIFT without touching the rest of the pipeline.
#pragma once

#include <memory>
#include <opencv2/core.hpp>
#include <vector>

namespace os {

class FeatureExtractor {
 public:
  virtual ~FeatureExtractor() = default;
  // gray: CV_8UC1. Descriptors: one CV_32F row per keypoint, compared with L2.
  virtual void detect(const cv::Mat& gray, std::vector<cv::KeyPoint>& kps, cv::Mat& desc) = 0;
  virtual const char* name() const = 0;
};

// SIFT (patent-free since 2020, in OpenCV's main repository) with RootSIFT
// descriptors, which match noticeably better under L2.
std::unique_ptr<FeatureExtractor> createSiftExtractor(int maxFeatures, double contrastThreshold = 0.02);

}  // namespace os
