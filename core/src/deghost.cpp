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

// Optical flow a -> b over each overlap of two frames: a(x) ~ b(x + flow(x)).
struct PairFlow {
  int a = 0, b = 0;
  int shift = 0;   // b's footprint offset on an equirect canvas (one turn to either side)
  cv::Rect box;    // canvas rectangle, in a's unwrapped coordinates
  cv::Mat flow;    // CV_32FC2 over box, median-filtered; zero outside the overlap
  cv::Mat conf;    // CV_32F over box: trust in flow, in [0, 1]; zero outside the overlap
};

std::vector<PairFlow> pairFlows(const std::vector<const Warped*>& frames, const Canvas& c, float maxFlow, bool corners) {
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

std::vector<cv::Mat> deghostFields(const std::vector<const Warped*>& frames, const Canvas& c,
                                   const cv::Mat& labels, DeghostStats* stats) {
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
  std::vector<PairFlow> pfs = pairFlows(frames, c, maxFlow, false);
  const double fillSigma = std::max(3.0, sigma / 4);
  cv::parallel_for_(cv::Range(0, (int)pfs.size()), [&](const cv::Range& r) {
    for (int j = r.start; j < r.end; ++j) {
      PairFlow& pf = pfs[j];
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
    }
  });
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
