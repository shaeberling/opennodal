#include "deghost.h"

#include <algorithm>
#include <cmath>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/video/tracking.hpp>

#include "color.h"
#include "seams.h"

namespace os {

namespace {

// Pixels per radian where the canvas is least stretched.
double pxPerRad(const Canvas& c) {
  return c.kind == Canvas::kEquirect ? c.width / (2 * kPi) : c.width / (2 * c.capTan);
}

// 8-bit grey (sRGB-encoded luminance) of a warp; 0 outside its mask.
cv::Mat grey8(const Warped& w) {
  cv::Mat g(w.img.size(), CV_8U, cv::Scalar(0));
  for (int y = 0; y < g.rows; ++y) {
    const cv::Vec3f* p = w.img.ptr<cv::Vec3f>(y);
    const uint8_t* m = w.mask.ptr<uint8_t>(y);
    uint8_t* o = g.ptr<uint8_t>(y);
    for (int x = 0; x < g.cols; ++x) {
      if (!m[x]) continue;
      float l = 0.114f * p[x][0] + 0.587f * p[x][1] + 0.299f * p[x][2];
      o[x] = (uint8_t)std::lround(255.f * linearToSrgb(std::min(1.f, l)));
    }
  }
  return g;
}

// Pixel (x, y) of a canvas-sized map, wrapping x on equirect canvases; null outside.
template <typename T>
T* at(cv::Mat& m, const Canvas& c, int x, int y) {
  if (y < 0 || y >= m.rows) return nullptr;
  if (c.wrapX()) x = ((x % m.cols) + m.cols) % m.cols;
  else if (x < 0 || x >= m.cols) return nullptr;
  return &m.at<T>(y, x);
}

// Per-pixel trust in flow a->b, in [0, 1]: texture in both images times
// forward-backward agreement. Texture is the structure tensor's larger
// eigenvalue (an edge pins the flow across it, which is what a seam needs), or
// with `corners` its smaller one (both components pinned, as aligning needs:
// streaks of cloud and wires leave the flow along them free).
cv::Mat flowConfidence(const cv::Mat& ga, const cv::Mat& gb, const cv::Mat& fwd, const cv::Mat& bwd, bool corners) {
  auto texture = [corners](const cv::Mat& g) {
    cv::Mat gx, gy, xx, yy, xy;
    cv::Sobel(g, gx, CV_32F, 1, 0, 3, 1.0 / 8);
    cv::Sobel(g, gy, CV_32F, 0, 1, 3, 1.0 / 8);
    cv::boxFilter(gx.mul(gx), xx, -1, cv::Size(7, 7));
    cv::boxFilter(gy.mul(gy), yy, -1, cv::Size(7, 7));
    cv::boxFilter(gx.mul(gy), xy, -1, cv::Size(7, 7));
    cv::Mat t(g.size(), CV_32F);
    for (int y = 0; y < g.rows; ++y)
      for (int x = 0; x < g.cols; ++x) {
        float a = xx.at<float>(y, x), b = yy.at<float>(y, x), c = xy.at<float>(y, x);
        float root = std::sqrt(0.25f * (a - b) * (a - b) + c * c);
        float l = corners ? 0.5f * (a + b) - root : 0.5f * (a + b) + root;
        t.at<float>(y, x) = corners ? l / (l + 2.0f) : l / (l + 4.0f);  // ~2 grey levels per pixel of gradient
      }
    return t;
  };
  cv::Mat conf = cv::min(texture(ga), texture(gb));
  for (int y = 0; y < fwd.rows; ++y)
    for (int x = 0; x < fwd.cols; ++x) {
      cv::Vec2f f = fwd.at<cv::Vec2f>(y, x);
      int bx = std::clamp((int)std::lround(x + f[0]), 0, fwd.cols - 1);
      int by = std::clamp((int)std::lround(y + f[1]), 0, fwd.rows - 1);
      cv::Vec2f e = f + bwd.at<cv::Vec2f>(by, bx);
      float e2 = e.dot(e);
      conf.at<float>(y, x) *= std::exp(-e2 / (2 * 1.5f * 1.5f));
    }
  return conf;
}

// Repeating texture (siding, fences, tiles): where a patch of d matches itself
// shifted by s across its edges, a flow f there is as good as f + s, and DIS
// takes whichever is nearest its start. When the parallax is about one period,
// it lines up the wrong stripes, and the true motion of the edge above them is
// pulled the other way: straight lines bend. For every pixel this finds the
// shortest such s (3 px up to maxShift, along the gradient) and how well the
// patch matches itself there: 0 for a perfect repeat, about 1 for none.
void selfMatch(const cv::Mat& d, float maxShift, cv::Mat& score, cv::Mat& shift) {
  const cv::Size win(9, 9);
  cv::Mat mean, var;
  cv::boxFilter(d, mean, -1, win);
  cv::boxFilter((d - mean).mul(d - mean), var, -1, win);
  var = 2 * var + 8.0f;
  // Gradient direction from the structure tensor, in four bins (0, 45, 90, 135 deg).
  cv::Mat gx, gy, xx, yy, xy;
  cv::Sobel(d, gx, CV_32F, 1, 0, 3);
  cv::Sobel(d, gy, CV_32F, 0, 1, 3);
  cv::boxFilter(gx.mul(gx), xx, -1, win);
  cv::boxFilter(gy.mul(gy), yy, -1, win);
  cv::boxFilter(gx.mul(gy), xy, -1, win);
  cv::Mat bin(d.size(), CV_8U);
  for (int y = 0; y < d.rows; ++y)
    for (int x = 0; x < d.cols; ++x) {
      double th = 0.5 * std::atan2(2.0 * xy.at<float>(y, x), (double)xx.at<float>(y, x) - yy.at<float>(y, x));
      if (th < 0) th += kPi;
      bin.at<uint8_t>(y, x) = (uint8_t)((int)std::lround(th / (kPi / 4)) % 4);
    }
  score.create(d.size(), CV_32F);
  score.setTo(cv::Scalar(9.0f));
  shift.create(d.size(), CV_32FC2);
  shift.setTo(cv::Scalar(0, 0));
  const int K = (int)std::ceil(maxShift);
  const float dirs[4][2] = {{1, 0}, {0.70710678f, 0.70710678f}, {0, 1}, {-0.70710678f, 0.70710678f}};
  cv::Mat moved, diff, s;
  for (int b = 0; b < 4; ++b)
    for (int k = 3; k <= K; ++k) {
      const float dx = dirs[b][0] * k, dy = dirs[b][1] * k;
      // moved(x) = d(x + (dx, dy))
      cv::Mat M = (cv::Mat_<double>(2, 3) << 1, 0, -dx, 0, 1, -dy);
      cv::warpAffine(d, moved, M, d.size(), cv::INTER_LINEAR, cv::BORDER_REFLECT);
      cv::subtract(d, moved, diff);
      cv::boxFilter(diff.mul(diff), s, -1, win);
      cv::divide(s, var, s);
      for (int y = 0; y < d.rows; ++y) {
        const uint8_t* bn = bin.ptr<uint8_t>(y);
        const float* sv = s.ptr<float>(y);
        float* best = score.ptr<float>(y);
        cv::Vec2f* sh = shift.ptr<cv::Vec2f>(y);
        for (int x = 0; x < d.cols; ++x)
          if (bn[x] == b && sv[x] < best[x]) {
            best[x] = sv[x];
            sh[x] = cv::Vec2f(dx, dy);
          }
      }
    }
}

// Normalized convolution of flow weighted by w at sigma, 4 sigma and 12 sigma:
// each pixel takes the finest scale with enough support (zero where none has).
cv::Mat fillFrom(const cv::Mat& flow, const cv::Mat& w, double sigma) {
  std::vector<cv::Mat> ch;
  cv::split(flow, ch);
  const double scales[3] = {sigma, 4 * sigma, 12 * sigma};
  const double minSupport[3] = {0.1, 0.03, 0.01};
  cv::Mat out(flow.size(), CV_32FC2, cv::Scalar(0, 0)), have(flow.size(), CV_8U, cv::Scalar(0));
  for (int s = 0; s < 3; ++s) {
    cv::Mat den, n0, n1;
    cv::GaussianBlur(w, den, cv::Size(), scales[s]);
    cv::GaussianBlur(ch[0].mul(w), n0, cv::Size(), scales[s]);
    cv::GaussianBlur(ch[1].mul(w), n1, cv::Size(), scales[s]);
    for (int y = 0; y < flow.rows; ++y)
      for (int x = 0; x < flow.cols; ++x) {
        float dn = den.at<float>(y, x);
        if (have.at<uint8_t>(y, x) || dn < minSupport[s]) continue;
        out.at<cv::Vec2f>(y, x) = cv::Vec2f(n0.at<float>(y, x) / dn, n1.at<float>(y, x) / dn);
        have.at<uint8_t>(y, x) = 1;
      }
  }
  return out;
}

// Flow a -> b where the texture repeats, moved to the repeat nearest what the
// unambiguous flow around it says (normalized convolution of the flow where
// the texture does not repeat, at the finest of a few scales with support).
void resolveAliases(const cv::Mat& da, cv::Mat& flow, const cv::Mat& conf, float maxFlow, double sigma) {
  cv::Mat score, shift;
  selfMatch(da, maxFlow, score, shift);
  cv::Mat unique;
  cv::subtract(score, 0.25, unique);
  unique *= 1.0 / 0.3;
  cv::threshold(unique, unique, 1.0, 1.0, cv::THRESH_TRUNC);
  cv::threshold(unique, unique, 0.0, 0.0, cv::THRESH_TOZERO);
  const cv::Mat prior = fillFrom(flow, conf.mul(unique), sigma);
  for (int y = 0; y < flow.rows; ++y)
    for (int x = 0; x < flow.cols; ++x) {
      if (score.at<float>(y, x) >= 0.35f || conf.at<float>(y, x) <= 0.05f) continue;
      const cv::Vec2f f = flow.at<cv::Vec2f>(y, x), s = shift.at<cv::Vec2f>(y, x), p = prior.at<cv::Vec2f>(y, x);
      cv::Vec2f best = f;
      float bestD = (float)cv::norm(f - p);
      for (int k = -3; k <= 3; ++k) {
        if (k == 0) continue;
        cv::Vec2f g = f + (float)k * s;
        if (cv::norm(g) > maxFlow) continue;
        float dd = (float)cv::norm(g - p);
        if (dd < bestD) bestD = dd, best = g;
      }
      flow.at<cv::Vec2f>(y, x) = best;
    }
}

// Optical flow a -> b over each overlap of two frames: a(x) ~ b(x + flow(x)).
struct PairFlow {
  int a = 0, b = 0;
  int shift = 0;   // b's footprint offset on an equirect canvas (one turn to either side)
  cv::Rect box;    // canvas rectangle, in a's unwrapped coordinates
  cv::Mat flow;    // CV_32FC2 over box, median-filtered; zero outside the overlap
  cv::Mat conf;    // CV_32F over box: trust in flow, in [0, 1]; zero outside the overlap
};

std::vector<PairFlow> pairFlows(const std::vector<const Warped*>& frames, const Canvas& c, float maxFlow, bool corners,
                                bool aliases = false) {
  const int n = (int)frames.size();
  std::vector<cv::Mat> grey(n);
  cv::parallel_for_(cv::Range(0, n), [&](const cv::Range& r) {
    for (int i = r.start; i < r.end; ++i)
      if (!frames[i]->fp.empty() && !frames[i]->mask.empty()) grey[i] = grey8(*frames[i]);
  });
  // Overlapping pairs, as rectangles in a's (unwrapped) canvas coordinates.
  std::vector<PairFlow> jobs;
  for (int a = 0; a < n; ++a) {
    if (grey[a].empty()) continue;
    for (int b = a + 1; b < n; ++b) {
      if (grey[b].empty()) continue;
      for (int k : c.wrapX() ? std::vector<int>{0, -c.width, c.width} : std::vector<int>{0}) {
        cv::Rect r = frames[a]->fp.roi & (frames[b]->fp.roi + cv::Point(k, 0));
        if (r.width >= 16 && r.height >= 16) {
          PairFlow pf;
          pf.a = a, pf.b = b, pf.shift = k, pf.box = r;
          jobs.push_back(pf);
        }
      }
    }
  }
  cv::parallel_for_(cv::Range(0, (int)jobs.size()), [&](const cv::Range& range) {
    cv::Ptr<cv::DISOpticalFlow> dis = cv::DISOpticalFlow::create(cv::DISOpticalFlow::PRESET_MEDIUM);
    for (int j = range.start; j < range.end; ++j) {
      PairFlow& job = jobs[j];
      const Warped& A = *frames[job.a];
      const Warped& B = *frames[job.b];
      const cv::Rect ra = job.box - A.fp.roi.tl(), rb = job.box - cv::Point(job.shift, 0) - B.fp.roi.tl();
      cv::Mat both = A.mask(ra) & B.mask(rb);
      if (cv::countNonZero(both) < 256) continue;
      cv::Rect bb = cv::boundingRect(both);
      const int margin = 8;
      bb = cv::Rect(bb.x - margin, bb.y - margin, bb.width + 2 * margin, bb.height + 2 * margin) &
           cv::Rect(0, 0, job.box.width, job.box.height);
      if (bb.width < 16 || bb.height < 16) continue;
      // Where only one frame has pixels, both get that frame's: no flow there.
      cv::Mat ga = grey[job.a](ra)(bb).clone(), gb = grey[job.b](rb)(bb).clone();
      cv::Mat ma = A.mask(ra)(bb), mb = B.mask(rb)(bb);
      gb.copyTo(ga, ~ma & mb);
      ga.copyTo(gb, ~mb);
      // Flow on detail only: vignetting and exposure differences are smooth
      // brightness ramps, which DIS would read as motion.
      auto detail = [](const cv::Mat& g) {
        cv::Mat lo, d;
        cv::GaussianBlur(g, lo, cv::Size(), 6.0);
        cv::addWeighted(g, 1.0, lo, -1.0, 128.0, d, CV_8U);
        return d;
      };
      cv::Mat flow, back;
      const cv::Mat da = detail(ga), db = detail(gb);
      dis->calc(da, db, flow);
      dis->calc(db, da, back);
      // Trust flow only where both frames have texture (the sky and blank walls
      // give DIS nothing to hold on to) and where the two directions agree.
      cv::Mat conf = flowConfidence(ga, gb, flow, back, corners);
      cv::Mat inside = both(bb);
      std::vector<cv::Mat> ch;
      cv::split(flow, ch);
      for (auto& m : ch) cv::medianBlur(m, m, 5);
      cv::merge(ch, flow);
      if (aliases) {
        cv::Mat df;
        da.convertTo(df, CV_32F);
        resolveAliases(df, flow, conf, maxFlow, std::max(3.0, maxFlow / 4.0));
      }
      for (int y = 0; y < flow.rows; ++y) {
        cv::Vec2f* f = flow.ptr<cv::Vec2f>(y);
        float* cf = conf.ptr<float>(y);
        const uint8_t* m = inside.ptr<uint8_t>(y);
        for (int x = 0; x < flow.cols; ++x) {
          float len = std::hypot(f[x][0], f[x][1]);
          if (!m[x] || len > maxFlow) {
            f[x] = cv::Vec2f(0, 0);
            cf[x] = 0;
          }
        }
      }
      job.flow = flow;
      job.conf = conf;
      job.box = bb + job.box.tl();
      if (const char* dbg = getenv("OS_DEGHOST_DEBUG")) {
        std::vector<float> xs, ys;
        for (int y = 0; y < flow.rows; ++y)
          for (int x = 0; x < flow.cols; ++x)
            if (conf.at<float>(y, x) > 0.5f) xs.push_back(flow.at<cv::Vec2f>(y, x)[0]), ys.push_back(flow.at<cv::Vec2f>(y, x)[1]);
        auto pct = [](std::vector<float> v, double q) {
          std::nth_element(v.begin(), v.begin() + (size_t)(q * (v.size() - 1)), v.end());
          return v[(size_t)(q * (v.size() - 1))];
        };
        if (!xs.empty())
          fprintf(stderr, "[flow] c%d %2d-%2d n %6zu dx %6.1f %6.1f %6.1f  dy %6.1f %6.1f %6.1f\n", c.width, job.a, job.b,
                  xs.size(), pct(xs, 0.1), pct(xs, 0.5), pct(xs, 0.9), pct(ys, 0.1), pct(ys, 0.5), pct(ys, 0.9));
        {
          cv::FileStorage fsd(std::string(dbg) + "/c" + std::to_string(c.width) + (corners ? "a_" : "d_") +
                                  std::to_string(job.a) + "_" + std::to_string(job.b) + ".yml",
                              cv::FileStorage::WRITE);
          fsd << "flow" << flow << "conf" << conf << "ga" << ga << "gb" << gb << "box" << job.box << "bb" << bb;
        }
        cv::Mat vis;
        conf.convertTo(vis, CV_8U, 255);
        cv::Mat row;
        cv::hconcat(std::vector<cv::Mat>{ga, gb, vis}, row);
        cv::imwrite(std::string(dbg) + "/c" + std::to_string(c.width) + "_" + std::to_string(job.a) + "_" +
                        std::to_string(job.b) + ".png", row);
      }
    }
  });
  jobs.erase(std::remove_if(jobs.begin(), jobs.end(), [](const PairFlow& p) { return p.flow.empty(); }), jobs.end());
  return jobs;
}

}  // namespace

SeamStats seamError(const std::vector<const Warped*>& frames, const Canvas& c, const cv::Mat& labels) {
  const float maxFlow = (float)std::max(3.0, deg2rad(12.0) * pxPerRad(c));
  std::vector<PairFlow> pfs = pairFlows(frames, c, maxFlow, false);
  std::vector<float> lens;
  std::vector<std::pair<cv::Point, float>> all;
  auto label = [&](int x, int y) -> int {
    if (y < 0 || y >= labels.rows) return -1;
    if (c.wrapX()) x = ((x % labels.cols) + labels.cols) % labels.cols;
    else if (x < 0 || x >= labels.cols) return -1;
    uint16_t l = labels.at<uint16_t>(y, x);
    return l == kNoLabel ? -1 : l;
  };
  for (const PairFlow& pf : pfs) {
    for (int yy = 0; yy < pf.flow.rows; ++yy)
      for (int xx = 0; xx < pf.flow.cols; ++xx) {
        const float cf = pf.conf.at<float>(yy, xx);
        if (cf < 0.25f) continue;
        const int x = pf.box.x + xx, y = pf.box.y + yy;
        // On the equirect canvas the caps replace everything beyond 55 degrees.
        if (c.kind == Canvas::kEquirect && std::abs(90.0 - (y + 0.5) / c.height * 180.0) > 55.0) continue;
        const int l = label(x, y);
        if (l != pf.a && l != pf.b) continue;
        const int other = l == pf.a ? pf.b : pf.a;
        if (label(x + 1, y) != other && label(x - 1, y) != other && label(x, y + 1) != other && label(x, y - 1) != other)
          continue;
        const cv::Vec2f f = pf.flow.at<cv::Vec2f>(yy, xx);
        const float len = std::hypot(f[0], f[1]);
        lens.push_back(len);
        all.push_back({cv::Point(c.wrapX() ? ((x % c.width) + c.width) % c.width : x, y), len});
      }
  }
  SeamStats st;
  st.pixels = (int)lens.size();
  if (lens.empty()) return st;
  double sum = 0;
  int broken = 0;
  double excess = 0;
  for (float v : lens) sum += v, broken += v > 1.5f, excess += std::max(0.f, v - 1.f);
  st.meanPx = sum / lens.size();
  st.brokenPx = broken;
  st.excessPx = excess;
  st.brokenFrac = (double)broken / lens.size();
  std::nth_element(lens.begin(), lens.begin() + lens.size() * 95 / 100, lens.end());
  st.p95Px = lens[lens.size() * 95 / 100];
  // The worst places, at least 2 degrees apart.
  std::sort(all.begin(), all.end(), [](auto& p, auto& q) { return p.second > q.second; });
  const double minD = deg2rad(2.0) * pxPerRad(c);
  for (auto& p : all) {
    if (st.worst.size() >= 20 || p.second < 1.5f) break;
    bool near = false;
    for (auto& q : st.worst) near = near || cv::norm(p.first - q.first) < minD;
    if (!near) st.worst.push_back(p);
  }
  return st;
}

std::vector<FlowMatches> flowCorrespondences(const std::vector<const Warped*>& frames, const Canvas& c,
                                             double minConf, int maxPerPair) {
  const float maxFlow = (float)std::max(3.0, deg2rad(6.0) * pxPerRad(c));
  std::vector<FlowMatches> out;
  for (const PairFlow& pf : pairFlows(frames, c, maxFlow, true)) {
    // Trusted pixels on a grid, thinned to at most maxPerPair.
    int trusted = cv::countNonZero(pf.conf > minConf);
    if (trusted < 16) continue;
    int step = std::max(2, (int)std::ceil(std::sqrt((double)trusted / maxPerPair)));
    FlowMatches fm;
    fm.a = pf.a;
    fm.b = pf.b;
    for (int y = step / 2; y < pf.flow.rows; y += step)
      for (int x = step / 2; x < pf.flow.cols; x += step) {
        if (pf.conf.at<float>(y, x) <= minConf) continue;
        cv::Vec2f f = pf.flow.at<cv::Vec2f>(y, x);
        cv::Point2f p((float)(pf.box.x + x), (float)(pf.box.y + y));
        fm.pts.push_back({p, p + cv::Point2f(f[0], f[1])});
      }
    if (fm.pts.size() >= 8) out.push_back(std::move(fm));
  }
  return out;
}

namespace {

// High quality: each frame's displacement held at half the flow to its
// neighbour along every seam it has, and spread across the frame in between as
// smoothly as possible (the membrane through those values: Laplace's equation,
// free at the frame's own border). The default ramps the correction over a few
// degrees around each seam; a straight edge with a few degrees of parallax then
// bends there. Spread over the frame it tilts by as much, too gently to see.
cv::Mat spreadField(const Warped& w, int self, const Canvas& c, const cv::Mat& labels,
                    const std::vector<PairFlow>& pfs, const std::vector<std::vector<int>>& pairsOf,
                    const std::vector<const Warped*>& frames) {
  const cv::Rect roi = w.fp.roi;
  const cv::Mat& lab = labels;
  auto labelAt = [&](int cx, int cy) -> int {
    const uint16_t* l = at<const uint16_t>(const_cast<cv::Mat&>(lab), c, cx, cy);
    return (l && *l != kNoLabel) ? (int)*l : -1;
  };
  // Half the flow to `other` at canvas point (cx, cy) of this frame's coordinates, if measured.
  auto halfFlow = [&](int other, int cx, int cy, cv::Vec2f& out) {
    for (int j : pairsOf[self]) {
      const PairFlow& pf = pfs[j];
      if (pf.a != other && pf.b != other) continue;
      // The pair's box is in a's unwrapped coordinates; b's are offset by shift.
      int ax = cx, ay = cy;
      if (self == pf.b) ax = cx + pf.shift;
      for (int k : c.wrapX() ? std::vector<int>{0, -c.width, c.width} : std::vector<int>{0}) {
        cv::Point p(ax + k - pf.box.x, ay - pf.box.y);
        if (p.x < 0 || p.y < 0 || p.x >= pf.box.width || p.y >= pf.box.height) continue;
        cv::Vec2f f = pf.flow.at<cv::Vec2f>(p);
        out = self == pf.a ? -0.5f * f : 0.5f * f;
        return true;
      }
    }
    return false;
  };
  (void)frames;
  // Seam constraints at full canvas resolution, averaged into a coarse grid.
  const int step = std::max(1, (int)std::ceil(std::max(roi.width, roi.height) / 160.0));
  const int gw = (roi.width + step - 1) / step, gh = (roi.height + step - 1) / step;
  cv::Mat sum(gh, gw, CV_32FC2, cv::Scalar(0, 0)), cnt(gh, gw, CV_32F, cv::Scalar(0)), inside(gh, gw, CV_8U, cv::Scalar(0));
  int constraints = 0;
  for (int y = 0; y < roi.height; ++y) {
    const uint8_t* m = w.mask.ptr<uint8_t>(y);
    for (int x = 0; x < roi.width; ++x) {
      if (!m[x]) continue;
      inside.at<uint8_t>(y / step, x / step) = 1;
      const int cx = roi.x + x, cy = roi.y + y;
      const int l = labelAt(cx, cy);
      if (l < 0) continue;
      // A seam pixel: this frame on one side, a neighbour on the other.
      int other = -1;
      const int nx[4] = {cx + 1, cx - 1, cx, cx}, ny[4] = {cy, cy, cy + 1, cy - 1};
      for (int k = 0; k < 4 && other < 0; ++k) {
        int ln = labelAt(nx[k], ny[k]);
        if (ln < 0 || ln == l) continue;
        if (l == self && ln != self) other = ln;
        else if (ln == self && l != self) other = l;
      }
      if (other < 0) continue;
      cv::Vec2f h;
      if (!halfFlow(other, cx, cy, h)) h = cv::Vec2f(0, 0);  // no overlap measured: hold still
      sum.at<cv::Vec2f>(y / step, x / step) += h;
      cnt.at<float>(y / step, x / step) += 1;
      ++constraints;
    }
  }
  if (constraints == 0) return cv::Mat();
  cv::Mat u(gh, gw, CV_32FC2, cv::Scalar(0, 0)), fixed(gh, gw, CV_8U, cv::Scalar(0));
  for (int y = 0; y < gh; ++y)
    for (int x = 0; x < gw; ++x)
      if (cnt.at<float>(y, x) > 0) {
        u.at<cv::Vec2f>(y, x) = sum.at<cv::Vec2f>(y, x) / cnt.at<float>(y, x);
        fixed.at<uint8_t>(y, x) = 1;
      }
  // Start from the constraints spread by a wide blur, then relax (SOR, free borders).
  {
    cv::Mat wsum, usum;
    const double s0 = std::max(gw, gh) / 4.0;
    fixed.convertTo(wsum, CV_32F);
    cv::GaussianBlur(wsum, wsum, cv::Size(), s0);
    cv::GaussianBlur(u, usum, cv::Size(), s0);  // u is zero where not fixed
    for (int y = 0; y < gh; ++y)
      for (int x = 0; x < gw; ++x)
        if (!fixed.at<uint8_t>(y, x) && wsum.at<float>(y, x) > 1e-6f)
          u.at<cv::Vec2f>(y, x) = usum.at<cv::Vec2f>(y, x) / wsum.at<float>(y, x);
  }
  const float omega = 1.85f;
  for (int it = 0; it < 3000; ++it) {
    float change = 0;
    for (int y = 0; y < gh; ++y)
      for (int x = 0; x < gw; ++x) {
        if (!inside.at<uint8_t>(y, x) || fixed.at<uint8_t>(y, x)) continue;
        cv::Vec2f acc(0, 0);
        int n = 0;
        const int xs[4] = {x + 1, x - 1, x, x}, ys[4] = {y, y, y + 1, y - 1};
        for (int k = 0; k < 4; ++k) {
          if (xs[k] < 0 || ys[k] < 0 || xs[k] >= gw || ys[k] >= gh || !inside.at<uint8_t>(ys[k], xs[k])) continue;
          acc += u.at<cv::Vec2f>(ys[k], xs[k]);
          ++n;
        }
        if (n == 0) continue;
        cv::Vec2f& v = u.at<cv::Vec2f>(y, x);
        cv::Vec2f nv = v + omega * (acc / (float)n - v);
        change = std::max(change, (float)cv::norm(nv - v));
        v = nv;
      }
    if (change < 0.002f) break;
  }
  cv::Mat field;
  cv::resize(u, field, cv::Size(gw * step, gh * step), 0, 0, cv::INTER_LINEAR);
  field = field(cv::Rect(0, 0, roi.width, roi.height)).clone();
  cv::GaussianBlur(field, field, cv::Size(), std::max(1.0, step / 2.0));
  return field;
}

}  // namespace

std::vector<cv::Mat> deghostFields(const std::vector<const Warped*>& frames, const Canvas& c,
                                   const cv::Mat& labels, DeghostStats* stats, bool hq) {
  const bool spread = hq;
  const int n = (int)frames.size();
  std::vector<cv::Mat> fields(n);
  if (n < 2) return fields;
  const double ppr = pxPerRad(c);
  // How fast a frame hands over to its neighbour around a seam (the width of the
  // displacement ramp; narrower bends straight lines visibly), how far from its
  // own border a frame starts to count, and the largest believable flow.
  const double sigma = std::max(2.0, deg2rad(4.0) * ppr);
  const double featherPx = std::max(2.0, deg2rad(1.0) * ppr);
  const float maxFlow = (float)std::max(3.0, deg2rad(4.0) * ppr);

  // Each frame's say in the output: its seam region, blurred, faded out towards
  // its own border; normalised by the sum over all frames.
  std::vector<cv::Mat> say(n);
  cv::Mat total(labels.size(), CV_32F, cv::Scalar(0));
  cv::parallel_for_(cv::Range(0, n), [&](const cv::Range& r) {
    for (int i = r.start; i < r.end; ++i) {
      const Warped& w = *frames[i];
      if (w.fp.empty() || w.mask.empty()) continue;
      const cv::Rect roi = w.fp.roi;
      cv::Mat own(roi.size(), CV_32F, cv::Scalar(0));
      for (int y = 0; y < roi.height; ++y) {
        const uint8_t* m = w.mask.ptr<uint8_t>(y);
        float* o = own.ptr<float>(y);
        for (int x = 0; x < roi.width; ++x) {
          if (!m[x]) continue;
          const uint16_t* l = at<const uint16_t>(const_cast<cv::Mat&>(labels), c, roi.x + x, roi.y + y);
          if (l && *l == i) o[x] = 1;
        }
      }
      cv::GaussianBlur(own, own, cv::Size(), sigma, sigma, cv::BORDER_CONSTANT);
      cv::Mat dist, padded;
      cv::copyMakeBorder(w.mask, padded, 1, 1, 1, 1, cv::BORDER_CONSTANT, 0);
      cv::distanceTransform(padded, dist, cv::DIST_L2, 3);
      dist = dist(cv::Rect(1, 1, roi.width, roi.height));
      cv::Mat feather;
      dist.convertTo(feather, CV_32F, 1.0 / featherPx);
      cv::min(feather, 1.0, feather);
      say[i] = own.mul(feather);
    }
  });
  for (int i = 0; i < n; ++i) {
    if (say[i].empty()) continue;
    const cv::Rect roi = frames[i]->fp.roi;
    for (int y = 0; y < roi.height; ++y) {
      const float* s = say[i].ptr<float>(y);
      for (int x = 0; x < roi.width; ++x)
        if (s[x] > 0)
          if (float* t = at<float>(total, c, roi.x + x, roi.y + y)) *t += s[x];
    }
  }

  // Flow over every overlap; untrusted pixels filled from trusted neighbours,
  // fading to no displacement far from any.
  std::vector<PairFlow> pfs = pairFlows(frames, c, maxFlow, false, hq);
  const double fillSigma = std::max(3.0, sigma / 4);
  // Spread mode: the fill the default uses, kept for the statistics only, so
  // the two modes report the same thing.
  std::vector<cv::Mat> statFlows(spread ? pfs.size() : 0);
  cv::parallel_for_(cv::Range(0, (int)pfs.size()), [&](const cv::Range& r) {
    for (int j = r.start; j < r.end; ++j) {
      PairFlow& pf = pfs[j];
      cv::Mat raw = spread ? pf.flow.clone() : cv::Mat();
      std::vector<cv::Mat> ch;
      cv::split(pf.flow, ch);
      cv::Mat cs, num0, num1;
      cv::GaussianBlur(pf.conf, cs, cv::Size(), fillSigma);
      cv::GaussianBlur(ch[0].mul(pf.conf), num0, cv::Size(), fillSigma);
      cv::GaussianBlur(ch[1].mul(pf.conf), num1, cv::Size(), fillSigma);
      cv::Mat den = cs + 0.05;
      cv::divide(num0, den, ch[0]);
      cv::divide(num1, den, ch[1]);
      cv::merge(ch, pf.flow);
      if (spread) {
        statFlows[j] = pf.flow;
        // Seams often run where the flow is least trusted (near a frame's
        // border): take the nearest trusted flow, at the finest scale that has
        // some, rather than fading to none.
        pf.flow = fillFrom(raw, pf.conf, fillSigma);
      }
    }
  });
  if (spread) {
    std::vector<std::vector<int>> pairsOf(n);
    for (size_t j = 0; j < pfs.size(); ++j) {
      pairsOf[pfs[j].a].push_back((int)j);
      pairsOf[pfs[j].b].push_back((int)j);
    }
    cv::parallel_for_(cv::Range(0, n), [&](const cv::Range& r) {
      for (int i = r.start; i < r.end; ++i)
        if (!frames[i]->fp.empty() && !frames[i]->mask.empty())
          fields[i] = spreadField(*frames[i], i, c, labels, pfs, pairsOf, frames);
    });
    double maxShift = 0;
    std::vector<float> lens;
    for (const cv::Mat& sf : statFlows)
      for (int y = 0; y < sf.rows; y += 4)
        for (int x = 0; x < sf.cols; x += 4) {
          cv::Vec2f f = sf.at<cv::Vec2f>(y, x);
          if (f[0] != 0 || f[1] != 0) lens.push_back(std::hypot(f[0], f[1]));
        }
    for (auto& f : fields) {
      if (f.empty()) continue;
      std::vector<cv::Mat> ch;
      cv::split(f, ch);
      cv::Mat mag;
      cv::magnitude(ch[0], ch[1], mag);
      double mx;
      cv::minMaxLoc(mag, nullptr, &mx);
      maxShift = std::max(maxShift, mx);
    }
    if (stats) {
      stats->pairs = (int)pfs.size();
      stats->maxShiftPx = maxShift;
      if (!lens.empty()) {
        double sum = 0;
        for (float l : lens) sum += l;
        stats->meanFlowPx = sum / lens.size();
        std::nth_element(lens.begin(), lens.begin() + lens.size() * 95 / 100, lens.end());
        stats->p95FlowPx = lens[lens.size() * 95 / 100];
      }
    }
    return fields;
  }
  std::vector<cv::Mat> flows(pfs.size());
  std::vector<cv::Rect> boxes(pfs.size());
  struct Job {
    int a, b, shift;
  };
  std::vector<Job> jobs(pfs.size());
  for (size_t j = 0; j < pfs.size(); ++j) {
    flows[j] = pfs[j].flow;
    boxes[j] = pfs[j].box;
    jobs[j] = {pfs[j].a, pfs[j].b, pfs[j].shift};
  }

  // u_a = -sum_b w_b f_ab: frame a samples where its content meets the others'.
  for (int i = 0; i < n; ++i)
    if (!say[i].empty()) fields[i] = cv::Mat(frames[i]->fp.roi.size(), CV_32FC2, cv::Scalar(0, 0));
  std::vector<float> lens;
  int measured = 0;
  for (size_t j = 0; j < jobs.size(); ++j) {
    if (flows[j].empty()) continue;
    ++measured;
    const Job& job = jobs[j];
    const cv::Rect box = boxes[j];
    const cv::Point oa = frames[job.a]->fp.roi.tl(), ob = frames[job.b]->fp.roi.tl() + cv::Point(job.shift, 0);
    for (int y = 0; y < box.height; ++y) {
      const cv::Vec2f* f = flows[j].ptr<cv::Vec2f>(y);
      const int cy = box.y + y;
      for (int x = 0; x < box.width; ++x) {
        if (f[x][0] == 0 && f[x][1] == 0) continue;
        const int cx = box.x + x;
        const float* t = at<float>(total, c, cx, cy);
        if (!t || *t <= 1e-4f) continue;
        const float wa = say[job.a].at<float>(cy - oa.y, cx - oa.x) / *t;
        const float wb = say[job.b].at<float>(cy - ob.y, cx - ob.x) / *t;
        fields[job.a].at<cv::Vec2f>(cy - oa.y, cx - oa.x) -= wb * f[x];
        fields[job.b].at<cv::Vec2f>(cy - ob.y, cx - ob.x) += wa * f[x];
        if ((x & 3) == 0 && (y & 3) == 0) lens.push_back(std::hypot(f[x][0], f[x][1]));
      }
    }
  }
  double maxShift = 0;
  for (auto& f : fields) {
    if (f.empty()) continue;
    cv::GaussianBlur(f, f, cv::Size(), 1.5);
    std::vector<cv::Mat> ch;
    cv::split(f, ch);
    cv::Mat mag;
    cv::magnitude(ch[0], ch[1], mag);
    double mx;
    cv::minMaxLoc(mag, nullptr, &mx);
    maxShift = std::max(maxShift, mx);
  }
  if (stats) {
    stats->pairs = measured;
    stats->maxShiftPx = maxShift;
    if (!lens.empty()) {
      double sum = 0;
      for (float l : lens) sum += l;
      stats->meanFlowPx = sum / lens.size();
      std::nth_element(lens.begin(), lens.begin() + lens.size() * 95 / 100, lens.end());
      stats->p95FlowPx = lens[lens.size() * 95 / 100];
    }
  }
  return fields;
}

}  // namespace os
