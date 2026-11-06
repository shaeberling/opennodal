#include "sim.h"

#include <algorithm>
#include <cmath>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>
#include <random>

#include "color.h"

namespace os {

namespace {
cv::Mat padWrap(const cv::Mat& m, int pad) {
  cv::Mat h, out;
  cv::copyMakeBorder(m, h, 0, 0, pad, pad, cv::BORDER_WRAP);
  cv::copyMakeBorder(h, out, pad, pad, 0, 0, cv::BORDER_REPLICATE);
  return out;
}
}  // namespace

bool SimScene::loadFromMat(const cv::Mat& img) {
  if (img.empty()) return false;
  cv::Mat base;
  if (img.type() == CV_8UC3) {
    base = img;
    linear_ = false;
  } else if (img.type() == CV_32FC3) {
    base = img;
    linear_ = true;
  } else if (img.type() == CV_8UC4) {
    cv::cvtColor(img, base, cv::COLOR_BGRA2BGR);
    linear_ = false;
  } else {
    return false;
  }
  W_ = base.cols;
  H_ = base.rows;
  levels_.clear();
  cv::Mat cur = base;
  for (int l = 0; l < 4 && cur.cols >= 256; ++l) {
    levels_.push_back(padWrap(cur, kPad));
    cv::Mat next;
    cv::resize(cur, next, cv::Size(cur.cols / 2, cur.rows / 2), 0, 0, cv::INTER_AREA);
    cur = next;
  }
  return true;
}

bool SimScene::load(const std::string& path) {
  cv::Mat img = cv::imread(path, cv::IMREAD_ANYDEPTH | cv::IMREAD_COLOR);
  if (img.empty()) return false;
  if (img.depth() == CV_32F) {
    if (img.channels() != 3) return false;
  } else if (img.depth() != CV_8U) {
    img.convertTo(img, CV_8U, 1.0 / 256.0);
  }
  return loadFromMat(img);
}

cv::Mat SimScene::render(const Mat3& R_wc, const SimRenderParams& p) const {
  CV_Assert(!levels_.empty());
  const int w = p.size.width, h = p.size.height;
  // Pick the pyramid level whose angular resolution is closest to (not coarser than) the output's.
  double outPxPerRad = p.K.f;
  double srcPxPerRad = W_ / (2 * kPi);
  int level = 0;
  while (level + 1 < (int)levels_.size() && srcPxPerRad / 2 >= outPxPerRad * 0.9) {
    srcPxPerRad /= 2;
    ++level;
  }
  const cv::Mat& src = levels_[level];
  const int Ws = W_ >> level, Hs = H_ >> level;

  cv::Mat mapx(h, w, CV_32F), mapy(h, w, CV_32F);
  const bool parallax = p.scene_distance > 0 && p.translation.norm() > 0;
  const Vec3 c = p.translation;
  const double D = p.scene_distance;
  cv::parallel_for_(cv::Range(0, h), [&](const cv::Range& r) {
    for (int y = r.start; y < r.end; ++y) {
      float* mx = mapx.ptr<float>(y);
      float* my = mapy.ptr<float>(y);
      for (int x = 0; x < w; ++x) {
        Vec3 wdir = R_wc * p.K.unproject(x, y);
        if (parallax) {
          double b = c.dot(wdir);
          double s = -b + std::sqrt(std::max(0.0, b * b - c.squaredNorm() + D * D));
          wdir = c + s * wdir;
        }
        double yaw, pitch;
        yawPitchFromDir(wdir, yaw, pitch);
        mx[x] = (float)((yaw + kPi) / (2 * kPi) * Ws - 0.5 + kPad);
        my[x] = (float)((kPi / 2 - pitch) / kPi * Hs - 0.5 + kPad);
      }
    }
  });
  cv::Mat sampled;
  cv::remap(src, sampled, mapx, mapy, p.cubic ? cv::INTER_CUBIC : cv::INTER_LINEAR, cv::BORDER_REPLICATE);

  cv::Mat lin;
  if (linear_) {
    lin = sampled;
  } else {
    srgb8ToLinear(sampled, lin);
  }
  const double diag2 = (double)(w * w + h * h) / 4.0;
  const bool vig = p.vignette_a != 0 || p.vignette_b != 0;
  cv::parallel_for_(cv::Range(0, h), [&](const cv::Range& r) {
    for (int y = r.start; y < r.end; ++y) {
      float* d = lin.ptr<float>(y);
      for (int x = 0; x < w; ++x) {
        double g = p.exposure;
        if (vig) {
          double dx = x + 0.5 - w / 2.0, dy = y + 0.5 - h / 2.0;
          double r2 = (dx * dx + dy * dy) / diag2;
          g *= 1 + p.vignette_a * r2 + p.vignette_b * r2 * r2;
        }
        d[3 * x] = (float)(std::max(0.f, d[3 * x]) * g);
        d[3 * x + 1] = (float)(std::max(0.f, d[3 * x + 1]) * g);
        d[3 * x + 2] = (float)(std::max(0.f, d[3 * x + 2]) * g);
      }
    }
  });
  cv::Mat out8;
  linearToSrgb8(lin, out8);
  if (p.noise_sigma > 0) {
    cv::Mat noise(out8.size(), CV_16SC3);
    cv::theRNG().state = p.seed;
    cv::randn(noise, 0, p.noise_sigma);
    cv::Mat tmp;
    out8.convertTo(tmp, CV_16SC3);
    tmp += noise;
    tmp.convertTo(out8, CV_8UC3);
  }
  return out8;
}

}  // namespace os
