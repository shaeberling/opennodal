#include "blend.h"

#include <algorithm>
#include <cmath>
#include <opencv2/imgproc.hpp>

#include "color.h"

namespace os {

namespace {
struct EncLut {
  // linear [0, 4] in 16384 steps -> encoded short
  std::vector<short> t;
  EncLut() : t(16385) {
    for (int i = 0; i <= 16384; ++i) {
      double v = i / 4096.0;
      double s = v <= 0.0031308 ? 12.92 * v : 1.055 * std::pow(v, 1 / 2.4) - 0.055;
      t[i] = (short)std::lround(s * kBlendScale);
    }
  }
};
const EncLut& encLut() {
  static EncLut l;
  return l;
}
}  // namespace

short encodeBlend(float v) {
  if (v <= 0) return 0;
  if (v < 0.004f) return (short)std::lround(12.92f * v * kBlendScale);
  float f = std::min(v, 4.0f) * 4096.f;
  int i = (int)f;
  float a = f - i;
  const auto& t = encLut().t;
  if (i >= 16384) return t[16384];
  return (short)std::lround(t[i] * (1 - a) + t[i + 1] * a);
}

float decodeBlendToLinear(short v) {
  float s = v / kBlendScale;
  if (s <= 0) return 0;
  return s <= 0.04045f ? s / 12.92f : std::pow((s + 0.055f) / 1.055f, 2.4f);
}

int autoBlendLevels(int W) {
  int l = (int)std::round(std::log2(std::max(256, W))) - 6;
  return std::clamp(l, 3, 8);
}

void pyrDownBorder(const cv::Mat& src, cv::Mat& dst, bool wrapX) {
  const int p = 4;
  cv::Mat h, v;
  cv::copyMakeBorder(src, h, 0, 0, p, p, wrapX ? cv::BORDER_WRAP : cv::BORDER_REFLECT_101);
  cv::copyMakeBorder(h, v, p, p, 0, 0, cv::BORDER_REFLECT_101);
  cv::Mat d;
  cv::pyrDown(v, d, cv::Size((v.cols + 1) / 2, (v.rows + 1) / 2));
  dst = d(cv::Rect(p / 2, p / 2, (src.cols + 1) / 2, (src.rows + 1) / 2)).clone();
}

void pyrUpBorder(const cv::Mat& src, cv::Mat& dst, cv::Size dstSize, bool wrapX) {
  const int p = 2;
  cv::Mat h, v;
  cv::copyMakeBorder(src, h, 0, 0, p, p, wrapX ? cv::BORDER_WRAP : cv::BORDER_REFLECT_101);
  cv::copyMakeBorder(h, v, p, p, 0, 0, cv::BORDER_REFLECT_101);
  cv::Mat u;
  cv::pyrUp(v, u, cv::Size(v.cols * 2, v.rows * 2));
  dst = u(cv::Rect(2 * p, 2 * p, dstSize.width, dstSize.height)).clone();
}

MultiBandBlender::MultiBandBlender(const Canvas& c, int levels)
    : canvas_(c), levels_(levels), wrap_(c.wrapX()) {
  int w = c.width, h = c.height;
  for (int l = 0; l <= levels_; ++l) {
    lap_.emplace_back(h, w, CV_16SC3, cv::Scalar::all(0));
    weight_.emplace_back(h, w, CV_32F, cv::Scalar(0));
    w = (w + 1) / 2;
    h = (h + 1) / 2;
  }
}

// Fills pixels outside `valid` with a smooth extrapolation (push-pull), so the
// Laplacian pyramid sees no artificial edges at the frame border.
static void fillInvalid(cv::Mat& img16, const cv::Mat& valid, bool wrapX) {
  if (cv::countNonZero(valid) == (int)valid.total()) return;
  cv::Mat I1, M1;
  pyrDownBorder(img16, I1, wrapX);
  pyrDownBorder(valid, M1, wrapX);
  std::vector<cv::Mat> I, M;
  cv::Mat If, Mf;
  I1.convertTo(If, CV_32FC3);
  M1.convertTo(Mf, CV_32F, 1.0 / 255);
  I.push_back(If);
  M.push_back(Mf);
  while (I.back().cols > 2 && I.back().rows > 2) {
    cv::Mat a, b;
    pyrDownBorder(I.back(), a, wrapX);
    pyrDownBorder(M.back(), b, wrapX);
    I.push_back(a);
    M.push_back(b);
  }
  // Top: normalise.
  cv::Mat F;
  {
    cv::Mat m3;
    cv::Mat Mt = cv::max(M.back(), 1e-6);
    cv::Mat ch[3];
    cv::split(I.back(), ch);
    for (auto& c : ch) c /= Mt;
    cv::merge(ch, 3, F);
  }
  for (int k = (int)I.size() - 2; k >= 0; --k) {
    cv::Mat U;
    pyrUpBorder(F, U, I[k].size(), wrapX);
    cv::Mat inv = 1.0 - cv::min(M[k], 1.0);
    cv::Mat inv3;
    cv::Mat chs[3] = {inv, inv, inv};
    cv::merge(chs, 3, inv3);
    F = I[k] + U.mul(inv3);
    // Where coverage is partial, I[k] is premultiplied: normalise there too.
    cv::Mat norm = cv::min(M[k], 1.0) + inv;  // == 1, kept for clarity
    (void)norm;
  }
  cv::Mat F16, U0;
  F.convertTo(F16, CV_16SC3);
  pyrUpBorder(F16, U0, img16.size(), wrapX);
  U0.copyTo(img16, valid == 0);
}

void MultiBandBlender::feed(const cv::Mat& img, const cv::Mat& valid, const cv::Mat& weight,
                            const Footprint& fp) {
  if (fp.empty()) return;
  const int W = canvas_.width, H = canvas_.height;
  const int align = 1 << levels_;
  const int gap = 3 * align;
  cv::Rect r = fp.roi;
  auto floorDiv = [](int a, int b) { return (a >= 0) ? a / b : -((-a + b - 1) / b); };
  int x0 = floorDiv(r.x - gap, align) * align;
  int x1 = floorDiv(r.x + r.width + gap + align - 1, align) * align;
  int y0 = std::max(0, floorDiv(r.y - gap, align) * align);
  int y1 = std::min(H, floorDiv(r.y + r.height + gap + align - 1, align) * align);
  bool selfWrap = false;
  if (!wrap_) {
    x0 = std::max(0, x0);
    x1 = std::min(W, x1);
  } else if (fp.fullWidth || x1 - x0 >= W) {
    selfWrap = true;
    x0 = 0;
    x1 = W;
  }
  const cv::Size ps(x1 - x0, y1 - y0);
  if (ps.width <= 0 || ps.height <= 0) return;

  // Place the frame into its padded region (columns modulo W when it wraps onto itself).
  cv::Mat enc(ps, CV_16SC3, cv::Scalar::all(0));
  cv::Mat val(ps, CV_8U, cv::Scalar(0)), wgt(ps, CV_8U, cv::Scalar(0));
  cv::parallel_for_(cv::Range(0, r.height), [&](const cv::Range& rr) {
    for (int y = rr.start; y < rr.end; ++y) {
      int py = r.y + y - y0;
      if (py < 0 || py >= ps.height) continue;
      const float* s = img.ptr<float>(y);
      const uint8_t* v = valid.ptr<uint8_t>(y);
      const uint8_t* wm = weight.ptr<uint8_t>(y);
      short* e = enc.ptr<short>(py);
      uint8_t* vo = val.ptr<uint8_t>(py);
      uint8_t* wo = wgt.ptr<uint8_t>(py);
      for (int x = 0; x < r.width; ++x) {
        if (!v[x]) continue;
        int px = r.x + x - x0;
        if (selfWrap) px = ((r.x + x) % W + W) % W;
        if (px < 0 || px >= ps.width) continue;
        e[3 * px] = encodeBlend(s[3 * x]);
        e[3 * px + 1] = encodeBlend(s[3 * x + 1]);
        e[3 * px + 2] = encodeBlend(s[3 * x + 2]);
        vo[px] = 255;
        wo[px] = wm[x] ? 255 : 0;
      }
    }
  });
  fillInvalid(enc, val, selfWrap);

  // Gaussian, then Laplacian pyramid of the image; Gaussian pyramid of the weights.
  std::vector<cv::Mat> G(levels_ + 1), Wt(levels_ + 1);
  G[0] = enc;
  wgt.convertTo(Wt[0], CV_32F, 1.0 / 255);
  for (int l = 0; l < levels_; ++l) {
    pyrDownBorder(G[l], G[l + 1], selfWrap);
    pyrDownBorder(Wt[l], Wt[l + 1], selfWrap);
  }
  for (int l = 0; l <= levels_; ++l) {
    cv::Mat lap;
    if (l < levels_) {
      cv::Mat up;
      pyrUpBorder(G[l + 1], up, G[l].size(), selfWrap);
      cv::subtract(G[l], up, lap, cv::noArray(), CV_16SC3);
    } else {
      lap = G[l];
    }
    const int ox = x0 >> l, oy = y0 >> l;
    const int Wl = lap_[l].cols, Hl = lap_[l].rows;
    cv::Mat& dst = lap_[l];
    cv::Mat& dw = weight_[l];
    const cv::Mat& wl = Wt[l];
    cv::parallel_for_(cv::Range(0, lap.rows), [&](const cv::Range& rr) {
      for (int y = rr.start; y < rr.end; ++y) {
        int gy = oy + y;
        if (gy < 0 || gy >= Hl) continue;
        const short* s = lap.ptr<short>(y);
        const float* w = wl.ptr<float>(y);
        short* d = dst.ptr<short>(gy);
        float* dwp = dw.ptr<float>(gy);
        for (int x = 0; x < lap.cols; ++x) {
          float ww = w[x];
          if (ww <= 1e-5f) continue;
          int gx = ox + x;
          if (wrap_) gx = ((gx % Wl) + Wl) % Wl;
          else if (gx < 0 || gx >= Wl) continue;
          for (int c = 0; c < 3; ++c) {
            int v = d[3 * gx + c] + (int)std::lround(s[3 * x + c] * ww);
            d[3 * gx + c] = (short)std::clamp(v, -32768, 32767);
          }
          dwp[gx] += ww;
        }
      }
    });
  }
}

void MultiBandBlender::finish(cv::Mat& out, cv::Mat& coverage) {
  for (int l = 0; l <= levels_; ++l) {
    cv::Mat& L = lap_[l];
    const cv::Mat& Wl = weight_[l];
    cv::parallel_for_(cv::Range(0, L.rows), [&](const cv::Range& rr) {
      for (int y = rr.start; y < rr.end; ++y) {
        short* d = L.ptr<short>(y);
        const float* w = Wl.ptr<float>(y);
        for (int x = 0; x < L.cols; ++x) {
          float ww = w[x];
          if (ww > 1e-5f) {
            for (int c = 0; c < 3; ++c) d[3 * x + c] = (short)std::lround(d[3 * x + c] / ww);
          } else {
            d[3 * x] = d[3 * x + 1] = d[3 * x + 2] = 0;
          }
        }
      }
    });
  }
  cv::Mat cur = lap_[levels_];
  for (int l = levels_ - 1; l >= 0; --l) {
    cv::Mat up;
    pyrUpBorder(cur, up, lap_[l].size(), wrap_);
    cv::add(lap_[l], up, cur, cv::noArray(), CV_16SC3);
    lap_[l + 1].release();
    weight_[l + 1].release();
  }
  out = cur;
  coverage = weight_[0] > 1e-5f;
  lap_.clear();
  weight_.clear();
}

}  // namespace os
