#include "photometric.h"

#include <Eigen/Cholesky>
#include <Eigen/Dense>
#include <algorithm>
#include <cmath>
#include <random>

namespace os {

namespace {
struct Obs {
  int i, j;
  float li[3], lj[3];  // log observed values
  float r2i, r2j;
};
}  // namespace

PhotometricResult solvePhotometric(const std::vector<PhotometricInput>& frames, int W,
                                   bool solveVig, double sigmaG) {
  PhotometricResult res;
  const int N = (int)frames.size();
  res.correction.assign(N, {1.0, 1.0, 1.0});
  if (N < 2) return res;

  // Gather observations: every canvas pixel seen by several frames, all pairs there.
  const int H = W / 2;
  std::vector<std::vector<std::pair<int, cv::Point>>> cover((size_t)W * H);
  for (int f = 0; f < N; ++f) {
    const Warped& w = *frames[f].w;
    if (w.fp.empty()) continue;
    for (int y = 0; y < w.fp.roi.height; ++y) {
      const uint8_t* m = w.mask.ptr<uint8_t>(y);
      int cy = w.fp.roi.y + y;
      if (cy < 0 || cy >= H) continue;
      for (int x = 0; x < w.fp.roi.width; ++x) {
        if (!m[x]) continue;
        int cx = ((w.fp.roi.x + x) % W + W) % W;
        cover[(size_t)cy * W + cx].push_back({f, cv::Point(x, y)});
      }
    }
  }
  std::vector<Obs> obs;
  const float lo = 0.004f, hi = 0.85f;
  auto good = [&](const float* v) {
    for (int c = 0; c < 3; ++c)
      if (v[c] < lo || v[c] > hi) return false;
    return true;
  };
  for (int y = 0; y < H; ++y) {
    // Equal-area weighting: subsample rows near the poles.
    double cosLat = std::cos((0.5 - (y + 0.5) / H) * kPi);
    for (int x = 0; x < W; ++x) {
      if (cosLat < 0.999 && ((x * 7919 + y * 104729) % 1000) > cosLat * 1000) continue;
      auto& cv = cover[(size_t)y * W + x];
      if (cv.size() < 2) continue;
      for (size_t a = 0; a < cv.size(); ++a) {
        for (size_t b = a + 1; b < cv.size(); ++b) {
          const Warped& wa = *frames[cv[a].first].w;
          const Warped& wb = *frames[cv[b].first].w;
          const float* va = wa.img.ptr<float>(cv[a].second.y) + 3 * cv[a].second.x;
          const float* vb = wb.img.ptr<float>(cv[b].second.y) + 3 * cv[b].second.x;
          if (!good(va) || !good(vb)) continue;
          Obs o;
          o.i = cv[a].first;
          o.j = cv[b].first;
          for (int c = 0; c < 3; ++c) {
            o.li[c] = std::log(va[c]);
            o.lj[c] = std::log(vb[c]);
          }
          o.r2i = wa.r2.at<float>(cv[a].second);
          o.r2j = wb.r2.at<float>(cv[b].second);
          obs.push_back(o);
        }
      }
    }
  }
  if (obs.size() > 150000) {
    std::mt19937 rng(7);
    std::shuffle(obs.begin(), obs.end(), rng);
    obs.resize(150000);
  }
  res.observations = (int)obs.size();
  if (obs.size() < 200) return res;

  // Unknowns: lg[3N] (log gain per frame and channel), then vignetting a, b, c.
  const int nv = solveVig ? 3 : 0;
  const int n = 3 * N + nv;
  Eigen::VectorXd x = Eigen::VectorXd::Zero(n);
  for (int f = 0; f < N; ++f)
    for (int c = 0; c < 3; ++c) x(3 * f + c) = frames[f].priorLogGain;
  const double huber = 0.05;
  auto logV = [&](double r2, const Eigen::VectorXd& p, double* dV) {
    if (!nv) return 0.0;
    double V = 1 + p(3 * N) * r2 + p(3 * N + 1) * r2 * r2 + p(3 * N + 2) * r2 * r2 * r2;
    V = std::max(V, 0.05);
    if (dV) {
      dV[0] = r2 / V;
      dV[1] = r2 * r2 / V;
      dV[2] = r2 * r2 * r2 / V;
    }
    return std::log(V);
  };
  auto rms = [&](const Eigen::VectorXd& p) {
    double s = 0;
    for (const Obs& o : obs) {
      double vi = logV(o.r2i, p, nullptr), vj = logV(o.r2j, p, nullptr);
      for (int c = 0; c < 3; ++c) {
        double e = (o.li[c] - vi - p(3 * o.i + c)) - (o.lj[c] - vj - p(3 * o.j + c));
        s += e * e;
      }
    }
    return std::sqrt(s / (3.0 * obs.size()));
  };
  res.rmsBefore = rms(x);
  double priorMean = 0;
  for (int f = 0; f < N; ++f) priorMean += frames[f].priorLogGain;
  priorMean /= N;

  for (int it = 0; it < 12; ++it) {
    Eigen::MatrixXd Hm = Eigen::MatrixXd::Zero(n, n);
    Eigen::VectorXd g = Eigen::VectorXd::Zero(n);
    for (const Obs& o : obs) {
      double dVi[3] = {0, 0, 0}, dVj[3] = {0, 0, 0};
      double vi = logV(o.r2i, x, dVi), vj = logV(o.r2j, x, dVj);
      for (int c = 0; c < 3; ++c) {
        double e = (o.li[c] - vi - x(3 * o.i + c)) - (o.lj[c] - vj - x(3 * o.j + c));
        double w = std::abs(e) <= huber ? 1.0 : huber / std::abs(e);
        int ii = 3 * o.i + c, jj = 3 * o.j + c;
        // de/dlg_i = -1, de/dlg_j = +1, de/dvig_k = -dVi[k] + dVj[k]
        Hm(ii, ii) += w;
        Hm(jj, jj) += w;
        Hm(ii, jj) -= w;
        Hm(jj, ii) -= w;
        g(ii) += w * -e;
        g(jj) += w * e;
        if (nv) {
          double dv[3];
          for (int k = 0; k < 3; ++k) dv[k] = -dVi[k] + dVj[k];
          for (int k = 0; k < 3; ++k) {
            int kk = 3 * N + k;
            g(kk) += w * dv[k] * e;
            Hm(kk, ii) += w * dv[k] * -1;
            Hm(ii, kk) += w * dv[k] * -1;
            Hm(kk, jj) += w * dv[k];
            Hm(jj, kk) += w * dv[k];
            for (int l = 0; l < 3; ++l) Hm(kk, 3 * N + l) += w * dv[k] * dv[l];
          }
        }
      }
    }
    // Priors: gains towards recorded exposure ratios, vignetting small, and the
    // gauge (mean log gain per channel) pinned to the recorded mean.
    const double wp = (double)obs.size() / N * 0.02 / (sigmaG * sigmaG) * 0.01;
    for (int f = 0; f < N; ++f) {
      for (int c = 0; c < 3; ++c) {
        int k = 3 * f + c;
        Hm(k, k) += wp;
        g(k) += wp * (x(k) - frames[f].priorLogGain);
      }
    }
    const double wgauge = (double)obs.size();
    for (int c = 0; c < 3; ++c) {
      double mean = 0;
      for (int f = 0; f < N; ++f) mean += x(3 * f + c);
      mean /= N;
      for (int a = 0; a < N; ++a) {
        g(3 * a + c) += wgauge * (mean - priorMean) / N;
        for (int b = 0; b < N; ++b) Hm(3 * a + c, 3 * b + c) += wgauge / ((double)N * N);
      }
    }
    if (nv) {
      const double wv = (double)obs.size() * 1e-3;
      for (int k = 0; k < 3; ++k) {
        Hm(3 * N + k, 3 * N + k) += wv;
        g(3 * N + k) += wv * x(3 * N + k);
      }
    }
    for (int k = 0; k < n; ++k) Hm(k, k) += 1e-6;
    Eigen::VectorXd dx = Hm.ldlt().solve(-g);
    if (!dx.allFinite()) break;
    x += dx;
    if (dx.norm() < 1e-6) break;
  }
  res.rmsAfter = rms(x);
  if (nv) {
    res.vig[0] = x(3 * N);
    res.vig[1] = x(3 * N + 1);
    res.vig[2] = x(3 * N + 2);
  }
  // Normalise so the geometric mean gain (green) is 1, then invert into corrections.
  double meanG = 0;
  for (int f = 0; f < N; ++f) meanG += x(3 * f + 1);
  meanG /= N;
  for (int f = 0; f < N; ++f)
    for (int c = 0; c < 3; ++c) res.correction[f][c] = std::exp(-(x(3 * f + c) - meanG));
  res.ok = true;
  return res;
}

}  // namespace os
