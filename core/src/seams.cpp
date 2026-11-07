#include "seams.h"

#include <algorithm>
#include <cmath>
#include <map>
#include <opencv2/imgproc.hpp>
#include <opencv2/imgproc/detail/gcgraph.hpp>
#include <queue>
#include <set>

#include "color.h"

namespace os {

namespace {

struct View {
  const Warped* w;
  cv::Mat inner;  // eroded mask
  // Canvas pixel -> ROI pixel; returns false if outside this frame's coverage.
  bool at(int cx, int cy, int W, bool wrap, int& lx, int& ly) const {
    const cv::Rect& r = w->fp.roi;
    ly = cy - r.y;
    if (ly < 0 || ly >= r.height) return false;
    lx = cx - r.x;
    if (wrap) {
      lx = ((lx % W) + W) % W;
      if (lx >= r.width) return false;
    }
    if (lx < 0 || lx >= r.width) return false;
    return inner.at<uint8_t>(ly, lx) != 0;
  }
};

// Linear -> sRGB through a table (the seam cost evaluates this millions of times).
struct SrgbLut {
  float t[4097];
  SrgbLut() {
    for (int i = 0; i <= 4096; ++i) t[i] = linearToSrgb(i / 4096.0f);
  }
  float operator()(float v) const {
    if (v <= 0) return 0;
    if (v >= 1) return 1;
    return t[(int)(v * 4096.0f + 0.5f)];
  }
};
const SrgbLut& srgbLut() {
  static SrgbLut l;
  return l;
}

inline float srgbDiff(const float* a, const float* b) {
  const SrgbLut& L = srgbLut();
  float s = 0;
  for (int c = 0; c < 3; ++c) s += std::abs(L(a[c]) - L(b[c]));
  return s;
}

}  // namespace

cv::Mat findSeams(const std::vector<const Warped*>& frames, const Canvas& c, bool graphCut, int bandPx) {
  const int W = c.width, H = c.height;
  const bool wrap = c.wrapX();
  cv::Mat labels(H, W, CV_16U, cv::Scalar(kNoLabel));
  cv::Mat best(H, W, CV_32F, cv::Scalar(-1.f));
  std::vector<View> views(frames.size());
  const cv::Mat k3 = cv::getStructuringElement(cv::MORPH_RECT, {3, 3});
  for (size_t f = 0; f < frames.size(); ++f) {
    views[f].w = frames[f];
    if (frames[f]->fp.empty()) continue;
    cv::erode(frames[f]->mask, views[f].inner, k3, {-1, -1}, 1, cv::BORDER_CONSTANT, 0);
    const cv::Rect& r = frames[f]->fp.roi;
    for (int y = 0; y < r.height; ++y) {
      int cy = r.y + y;
      if (cy < 0 || cy >= H) continue;
      const uint8_t* m = views[f].inner.ptr<uint8_t>(y);
      const float* e = frames[f]->edgeDist.ptr<float>(y);
      for (int x = 0; x < r.width; ++x) {
        if (!m[x]) continue;
        int cx = r.x + x;
        if (wrap) cx = ((cx % W) + W) % W;
        if (cx < 0 || cx >= W) continue;
        float& b = best.at<float>(cy, cx);
        if (e[x] > b) {
          b = e[x];
          labels.at<uint16_t>(cy, cx) = (uint16_t)f;
        }
      }
    }
  }
  if (!graphCut) return labels;

  if (bandPx <= 0) bandPx = std::max(8, W / 80);
  auto nb = [&](int x, int y, int k, int& nx, int& ny) {
    static const int dx[4] = {1, -1, 0, 0}, dy[4] = {0, 0, 1, -1};
    nx = x + dx[k];
    ny = y + dy[k];
    if (ny < 0 || ny >= H) return false;
    if (wrap) nx = (nx + W) % W;
    return nx >= 0 && nx < W;
  };

  // Adjacent label pairs.
  std::set<std::pair<int, int>> adj;
  for (int y = 0; y < H; ++y) {
    const uint16_t* L = labels.ptr<uint16_t>(y);
    for (int x = 0; x < W; ++x) {
      if (L[x] == kNoLabel) continue;
      for (int k = 0; k < 4; k += 2) {  // right and down suffice
        int nx, ny;
        if (!nb(x, y, k, nx, ny)) continue;
        uint16_t o = labels.at<uint16_t>(ny, nx);
        if (o != kNoLabel && o != L[x]) adj.insert({std::min<int>(o, L[x]), std::max<int>(o, L[x])});
      }
    }
  }

  cv::Mat bandId(H, W, CV_32S, cv::Scalar(-1));
  // Canvas region two frames can share: rows in both, columns in both (unwrapped).
  auto pairRegion = [&](int i, int j, int& y0, int& y1, int& x0, int& x1) {
    const Footprint& a = frames[i]->fp;
    const Footprint& b = frames[j]->fp;
    y0 = std::max({0, a.roi.y, b.roi.y});
    y1 = std::min({H, a.roi.y + a.roi.height, b.roi.y + b.roi.height});
    if (!wrap || a.fullWidth || b.fullWidth) {
      x0 = 0;
      x1 = W;
      if (!wrap) {
        x0 = std::max(a.roi.x, b.roi.x);
        x1 = std::min(a.roi.x + a.roi.width, b.roi.x + b.roi.width);
      }
      return;
    }
    int best = -1;
    for (int s = -1; s <= 1; ++s) {
      int lo = std::max(a.roi.x, b.roi.x + s * W), hi = std::min(a.roi.x + a.roi.width, b.roi.x + b.roi.width + s * W);
      if (hi - lo > best) {
        best = hi - lo;
        x0 = lo;
        x1 = hi;
      }
    }
    if (best <= 0) x1 = x0;
  };
  for (auto [i, j] : adj) {
    const View& A = views[i];
    const View& B = views[j];
    int ry0, ry1, rx0, rx1;
    pairRegion(i, j, ry0, ry1, rx0, rx1);
    // Band: pixels labelled i or j, covered by both, within bandPx of their shared boundary.
    std::vector<cv::Point> band;
    std::queue<std::pair<cv::Point, int>> q;
    auto both = [&](int x, int y) {
      int lx, ly;
      return A.at(x, y, W, wrap, lx, ly) && B.at(x, y, W, wrap, lx, ly);
    };
    for (int y = ry0; y < ry1; ++y) {
      const uint16_t* L = labels.ptr<uint16_t>(y);
      for (int ux = rx0; ux < rx1; ++ux) {
        int x = wrap ? ((ux % W) + W) % W : ux;
        if (L[x] != i && L[x] != j) continue;
        for (int k = 0; k < 4; ++k) {
          int nx, ny;
          if (!nb(x, y, k, nx, ny)) continue;
          uint16_t o = labels.at<uint16_t>(ny, nx);
          if ((o == i || o == j) && o != L[x] && both(x, y)) {
            if (bandId.at<int>(y, x) < 0) {
              bandId.at<int>(y, x) = (int)band.size();
              band.push_back({x, y});
              q.push({{x, y}, 0});
            }
            break;
          }
        }
      }
    }
    if (band.empty()) continue;
    while (!q.empty()) {
      auto [p, d] = q.front();
      q.pop();
      if (d >= bandPx) continue;
      for (int k = 0; k < 4; ++k) {
        int nx, ny;
        if (!nb(p.x, p.y, k, nx, ny)) continue;
        uint16_t o = labels.at<uint16_t>(ny, nx);
        if ((o != i && o != j) || bandId.at<int>(ny, nx) >= 0 || !both(nx, ny)) continue;
        bandId.at<int>(ny, nx) = (int)band.size();
        band.push_back({nx, ny});
        q.push({{nx, ny}, d + 1});
      }
    }
    // Per-pixel disagreement between the two frames.
    std::vector<float> D(band.size());
    for (size_t k = 0; k < band.size(); ++k) {
      int ax, ay, bx, by;
      A.at(band[k].x, band[k].y, W, wrap, ax, ay);
      B.at(band[k].x, band[k].y, W, wrap, bx, by);
      const float* va = A.w->img.ptr<float>(ay) + 3 * ax;
      const float* vb = B.w->img.ptr<float>(by) + 3 * bx;
      float d = srgbDiff(va, vb);
      // Gradient difference (right neighbour, when both have one).
      int ax2 = ax + 1, bx2 = bx + 1;
      if (ax2 < A.w->fp.roi.width && bx2 < B.w->fp.roi.width && A.inner.at<uint8_t>(ay, ax2) &&
          B.inner.at<uint8_t>(by, bx2)) {
        const float* va2 = A.w->img.ptr<float>(ay) + 3 * ax2;
        const float* vb2 = B.w->img.ptr<float>(by) + 3 * bx2;
        float ga[3], gb[3];
        for (int ch = 0; ch < 3; ++ch) {
          const SrgbLut& L = srgbLut();
          ga[ch] = L(va2[ch]) - L(va[ch]);
          gb[ch] = L(vb2[ch]) - L(vb[ch]);
        }
        d += 0.5f * (std::abs(ga[0] - gb[0]) + std::abs(ga[1] - gb[1]) + std::abs(ga[2] - gb[2]));
      }
      // Large disagreement (motion, parallax) costs superlinearly.
      D[k] = d + 4.f * d * d;
    }
    cv::detail::GCGraph<float> g((unsigned)band.size(), (unsigned)band.size() * 4);
    for (size_t k = 0; k < band.size(); ++k) g.addVtx();
    const float eps = 1e-3f;
    // Terminal weights kept: a band of isolated pixels (two frames sharing a
    // sliver) has no edges, and GCGraph::maxFlow asserts on an edgeless graph.
    std::vector<std::pair<float, float>> term(band.size());
    size_t edges = 0;
    for (size_t k = 0; k < band.size(); ++k) {
      const cv::Point p = band[k];
      float src = 0, snk = 0;
      for (int dir = 0; dir < 4; ++dir) {
        int nx, ny;
        if (!nb(p.x, p.y, dir, nx, ny)) continue;
        int id = bandId.at<int>(ny, nx);
        if (id >= 0) {
          if (dir == 0 || dir == 2) {  // each undirected edge once
            float w = 0.5f * (D[k] + D[id]) + eps;
            g.addEdges((int)k, id, w, w);
            ++edges;
          }
          continue;
        }
        // Outside the band: the neighbour's label is fixed.
        int lx, ly;
        uint16_t o = labels.at<uint16_t>(ny, nx);
        float w = D[k] + eps;
        if (o == i || !B.at(nx, ny, W, wrap, lx, ly)) src += w * 4;
        else if (o == j || !A.at(nx, ny, W, wrap, lx, ly)) snk += w * 4;
      }
      g.addTermWeights((int)k, src, snk);
      term[k] = {src, snk};
    }
    if (edges > 0) g.maxFlow();
    for (size_t k = 0; k < band.size(); ++k) {
      uint16_t& l = labels.at<uint16_t>(band[k].y, band[k].x);
      if (edges > 0) l = (uint16_t)(g.inSourceSegment((int)k) ? i : j);
      else if (term[k].first != term[k].second) l = (uint16_t)(term[k].first > term[k].second ? i : j);
      bandId.at<int>(band[k].y, band[k].x) = -1;
    }
  }
  return labels;
}

}  // namespace os
