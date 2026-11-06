#include "blend.h"

#include <algorithm>
#include <cmath>
#include <functional>
#include <opencv2/imgproc.hpp>

#include "color.h"
#include "memory.h"
#include <cstdio>
#include <cstdlib>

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

// A copy of src with p pixels of border: horizontal wrap (or reflect-101), vertical reflect-101.
cv::Mat padded(const cv::Mat& src, int p, bool wrapX) {
  cv::Mat out(src.rows + 2 * p, src.cols + 2 * p, src.type());
  src.copyTo(out(cv::Rect(p, p, src.cols, src.rows)));
  const int w = src.cols, h = src.rows;
  for (int k = 0; k < p; ++k) {
    int l, r;
    if (wrapX) {
      l = ((w - p + k) % w + w) % w;
      r = k % w;
    } else {
      l = std::min(w - 1, p - k);       // reflect-101: column p-k maps to -(p-k)
      r = std::max(0, w - 2 - k);
    }
    src.col(l).copyTo(out(cv::Rect(k, p, 1, h)));
    src.col(r).copyTo(out(cv::Rect(p + w + k, p, 1, h)));
  }
  for (int k = 0; k < p; ++k) {
    int t = std::min(h - 1, p - k) + p, b = std::max(0, h - 2 - k) + p;
    out.row(t).copyTo(out.row(k));
    out.row(b).copyTo(out.row(p + h + k));
  }
  return out;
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
  cv::Mat v = padded(src, p, wrapX);
  cv::Mat d;
  cv::pyrDown(v, d, cv::Size((v.cols + 1) / 2, (v.rows + 1) / 2));
  dst = d(cv::Rect(p / 2, p / 2, (src.cols + 1) / 2, (src.rows + 1) / 2));
}

void pyrUpBorder(const cv::Mat& src, cv::Mat& dst, cv::Size dstSize, bool wrapX) {
  const int p = 2;
  cv::Mat v = padded(src, p, wrapX);
  cv::Mat u;
  cv::pyrUp(v, u, cv::Size(v.cols * 2, v.rows * 2));
  dst = u(cv::Rect(2 * p, 2 * p, dstSize.width, dstSize.height));
}

void pyrUpStrips(const cv::Mat& src, cv::Size dstSize, bool wrapX,
                 const std::function<void(const cv::Mat& up, int y0)>& fn) {
  const int strip = 128;  // destination rows per strip (even)
  const int p = 2;
  const int sw = src.cols, sh = src.rows;
  auto reflect = [&](int r) {
    if (sh == 1) return 0;
    while (r < 0 || r >= sh) r = r < 0 ? -r : 2 * sh - 2 - r;
    return r;
  };
  for (int a = 0; a < dstSize.height; a += strip) {
    const int b = std::min(dstSize.height, a + strip);
    const int s0 = a / 2 - p, s1 = (b + 1) / 2 + p;  // src rows [s0, s1)
    cv::Mat rows(s1 - s0, sw, src.type());
    for (int r = s0; r < s1; ++r) src.row(reflect(r)).copyTo(rows.row(r - s0));
    // Horizontal padding only (rows already carry their vertical context).
    cv::Mat pr(rows.rows, sw + 2 * p, src.type());
    rows.copyTo(pr(cv::Rect(p, 0, sw, rows.rows)));
    for (int k = 0; k < p; ++k) {
      int l = wrapX ? ((sw - p + k) % sw + sw) % sw : std::min(sw - 1, p - k);
      int rr = wrapX ? k % sw : std::max(0, sw - 2 - k);
      rows.col(l).copyTo(pr(cv::Rect(k, 0, 1, rows.rows)));
      rows.col(rr).copyTo(pr(cv::Rect(p + sw + k, 0, 1, rows.rows)));
    }
    cv::Mat u;
    cv::pyrUp(pr, u, cv::Size(pr.cols * 2, pr.rows * 2));
    // u row 2*(r - s0) is source row r; destination row a is source row a/2.
    const int off = 2 * (a / 2 - s0) + (a % 2);
    fn(u(cv::Rect(2 * p, off, dstSize.width, b - a)), a);
  }
}

MultiBandBlender::MultiBandBlender(const Canvas& c, int levels)
    : canvas_(c), levels_(levels), wrap_(c.wrapX()) {
  int w = c.width, h = c.height;
  for (int l = 0; l <= levels_; ++l) {
    lap_.emplace_back(h, w, CV_16SC3, cv::Scalar::all(0));
    w = (w + 1) / 2;
    h = (h + 1) / 2;
  }
  covered_ = cv::Mat(c.height, c.width, CV_8U, cv::Scalar(0));
}

// Fills pixels outside `valid` with a smooth extrapolation (push-pull), so the
// Laplacian pyramid sees no artificial edges at the frame border.
static void fillInvalid(cv::Mat& img16, const cv::Mat& valid, bool wrapX) {
  if (cv::countNonZero(valid) == (int)valid.total()) return;
  // Levels 1 and 2 stay integer (img premultiplied by the mask: invalid pixels are 0);
  // the push-pull itself runs in float from level 2, at 1/16 of the area.
  cv::Mat I1, M1;
  {
    cv::Mat a, b;
    pyrDownBorder(img16, a, wrapX);
    pyrDownBorder(valid, b, wrapX);
    I1 = a.clone();
    M1 = b.clone();
  }
  std::vector<cv::Mat> I, M;
  {
    cv::Mat a, b, If, Mf;
    pyrDownBorder(I1, a, wrapX);
    pyrDownBorder(M1, b, wrapX);
    a.convertTo(If, CV_32FC3);
    b.convertTo(Mf, CV_32F, 1.0 / 255);
    I.push_back(If);
    M.push_back(Mf);
  }
  while (I.back().cols > 2 && I.back().rows > 2) {
    cv::Mat a, b;
    pyrDownBorder(I.back(), a, wrapX);
    pyrDownBorder(M.back(), b, wrapX);
    I.push_back(a.clone());
    M.push_back(b.clone());
  }
  cv::Mat F;
  {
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
    I[k].release();
  }
  // Level 1: F1 = I1 + (1 - M1) * up(F2), in place.
  cv::Mat F16;
  F.convertTo(F16, CV_16SC3);
  F.release();
  pyrUpStrips(F16, I1.size(), wrapX, [&](const cv::Mat& up, int y0) {
    for (int y = 0; y < up.rows; ++y) {
      short* d = I1.ptr<short>(y0 + y);
      const short* u = up.ptr<short>(y);
      const uint8_t* m = M1.ptr<uint8_t>(y0 + y);
      for (int x = 0; x < up.cols; ++x) {
        int k = 255 - m[x];
        if (!k) continue;
        for (int c = 0; c < 3; ++c) d[3 * x + c] = (short)(d[3 * x + c] + (u[3 * x + c] * k + 127) / 255);
      }
    }
  });
  M1.release();
  // Level 0: invalid pixels take up(F1).
  pyrUpStrips(I1, img16.size(), wrapX, [&](const cv::Mat& up, int y0) {
    cv::Mat dst = img16.rowRange(y0, y0 + up.rows);
    cv::Mat inv = valid.rowRange(y0, y0 + up.rows) == 0;
    up.copyTo(dst, inv);
  });
}

void MultiBandBlender::feed(const cv::Mat& img16, const cv::Mat& valid, const cv::Mat& weight,
                            const Footprint& fp) {
  if (fp.empty()) return;
  CV_Assert(img16.type() == CV_16SC3);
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
      const short* s = img16.ptr<short>(y);
      const uint8_t* v = valid.ptr<uint8_t>(y);
      const uint8_t* wm = weight.ptr<uint8_t>(y);
      short* e = enc.ptr<short>(py);
      uint8_t* vo = val.ptr<uint8_t>(py);
      uint8_t* wo = wgt.ptr<uint8_t>(py);
      uint8_t* cov = covered_.ptr<uint8_t>(r.y + y);
      for (int x = 0; x < r.width; ++x) {
        if (!v[x]) continue;
        int cx = r.x + x;
        int px = cx - x0;
        if (selfWrap) px = (cx % W + W) % W;
        if (px < 0 || px >= ps.width) continue;
        e[3 * px] = s[3 * x];
        e[3 * px + 1] = s[3 * x + 1];
        e[3 * px + 2] = s[3 * x + 2];
        vo[px] = 255;
        if (wm[x]) {
          wo[px] = 255;
          int gx = wrap_ ? (cx % W + W) % W : cx;
          if (gx >= 0 && gx < W) cov[gx] = 255;
        }
      }
    }
  });
  auto trace = [&](const char* what) {
    if (getenv("OS_MEMTRACE") && selfWrap) fprintf(stderr, "[mem]   feed %s: %.0f MB live\n", what, heapInUseBytes() / 1048576.0);
  };
  trace("placed");
  fillInvalid(enc, val, selfWrap);
  trace("filled");
  val.release();

  // Gaussian, then Laplacian pyramid of the image; Gaussian pyramid of the weights.
  std::vector<cv::Mat> G(levels_ + 1), Wt(levels_ + 1);
  G[0] = enc;
  wgt.convertTo(Wt[0], CV_16U, 256.0);  // 255 -> 65280
  wgt.release();
  for (int l = 0; l < levels_; ++l) {
    cv::Mat g, w;
    pyrDownBorder(G[l], g, selfWrap);
    pyrDownBorder(Wt[l], w, selfWrap);
    G[l + 1] = g.clone();
    Wt[l + 1] = w.clone();
  }
  trace("gaussian");
  // Laplacian levels, in place: G[l] -= up(G[l+1]).
  for (int l = 0; l < levels_; ++l) {
    pyrUpStrips(G[l + 1], G[l].size(), selfWrap, [&](const cv::Mat& up, int y0) {
      cv::Mat d = G[l].rowRange(y0, y0 + up.rows);
      cv::subtract(d, up, d, cv::noArray(), CV_16SC3);
    });
  }
  for (int l = 0; l <= levels_; ++l) {
    cv::Mat lap = G[l];
    G[l].release();
    const int ox = x0 >> l, oy = y0 >> l;
    const int Wl = lap_[l].cols, Hl = lap_[l].rows;
    cv::Mat& dst = lap_[l];
    const cv::Mat& wl = Wt[l];
    cv::parallel_for_(cv::Range(0, lap.rows), [&](const cv::Range& rr) {
      for (int y = rr.start; y < rr.end; ++y) {
        int gy = oy + y;
        if (gy < 0 || gy >= Hl) continue;
        const short* s = lap.ptr<short>(y);
        const uint16_t* w = wl.ptr<uint16_t>(y);
        short* d = dst.ptr<short>(gy);
        for (int x = 0; x < lap.cols; ++x) {
          if (w[x] < 8) continue;
          float ww = w[x] * (1.0f / 65280.0f);
          int gx = ox + x;
          if (wrap_) gx = ((gx % Wl) + Wl) % Wl;
          else if (gx < 0 || gx >= Wl) continue;
          for (int c = 0; c < 3; ++c) {
            int v = d[3 * gx + c] + (int)std::lround(s[3 * x + c] * ww);
            d[3 * gx + c] = (short)std::clamp(v, -32768, 32767);
          }
        }
      }
    });
    Wt[l].release();
  }
}

void MultiBandBlender::finish(cv::Mat& out, cv::Mat& coverage) {
  // The weights at each level sum to the Gaussian pyramid of the union of the
  // seam masks (the masks partition the covered area, and the pyramid is
  // linear), so normalising needs only that one mask, not per-level sums.
  // Level 0: the union mask is exactly 0 or 1.
  lap_[0].setTo(cv::Scalar::all(0), covered_ == 0);
  cv::Mat wl;
  for (int l = 1; l <= levels_; ++l) {
    cv::Mat next;
    if (l == 1) {
      cv::Mat c8;
      pyrDownBorder(covered_, c8, wrap_);
      c8.convertTo(next, CV_32F, 1.0 / 255);
    } else {
      pyrDownBorder(wl, next, wrap_);
    }
    wl = next.clone();
    cv::Mat& L = lap_[l];
    cv::parallel_for_(cv::Range(0, L.rows), [&](const cv::Range& rr) {
      for (int y = rr.start; y < rr.end; ++y) {
        short* d = L.ptr<short>(y);
        const float* w = wl.ptr<float>(y);
        for (int x = 0; x < L.cols; ++x) {
          float ww = w[x];
          if (ww > 0.999f && ww < 1.001f) continue;
          if (ww > 1e-4f) {
            for (int c = 0; c < 3; ++c) d[3 * x + c] = (short)std::clamp((int)std::lround(d[3 * x + c] / ww), -32768, 32767);
          } else {
            d[3 * x] = d[3 * x + 1] = d[3 * x + 2] = 0;
          }
        }
      }
    });
  }
  wl.release();
  for (int l = levels_ - 1; l >= 0; --l) {
    pyrUpStrips(lap_[l + 1], lap_[l].size(), wrap_, [&](const cv::Mat& up, int y0) {
      cv::Mat d = lap_[l].rowRange(y0, y0 + up.rows);
      cv::add(d, up, d, cv::noArray(), CV_16SC3);
    });
    lap_[l + 1].release();
  }
  out = lap_[0];
  coverage = covered_;
  lap_.clear();
  covered_.release();
}

}  // namespace os
