#include "parallax.h"

#include <Eigen/Dense>
#include <algorithm>
#include <cmath>
#include <random>

namespace os {

namespace {

struct Leftover {
  Vec3 b;  // the ray in camera b
  Vec3 r;  // what the reference rotation leaves of the match, on b's tangent plane (|r| ≈ the angle)
};

double pct(std::vector<double> v, double p) {
  if (v.empty()) return 0;
  size_t k = std::min(v.size() - 1, (size_t)(p * v.size()));
  std::nth_element(v.begin(), v.begin() + k, v.end());
  return v[k];
}

// A baseline t and a small rotation correction w: match k is explained when what
// is left of it after w runs along t's epipolar line through b.
struct Model {
  Vec3 t = Vec3::Zero();
  Vec3 w = Vec3::Zero();
};

Vec3 leftover(const Leftover& m, const Model& M) { return m.r - M.w.cross(m.b); }

// How far match k is off t's epipolar line (radians); < 0 at the epipole (no evidence).
double offLine(const Leftover& m, const Model& M) {
  Vec3 e = m.b.cross(M.t);
  double ne = e.norm();
  if (ne < 1e-6) return -1;
  return std::abs(leftover(m, M).dot(e)) / ne;
}

std::vector<int> explained(const std::vector<Leftover>& m, const Model& M, double thr) {
  std::vector<int> in;
  for (int k = 0; k < (int)m.size(); ++k) {
    double d = offLine(m[k], M);
    if (d >= 0 && d < thr) in.push_back(k);
  }
  return in;
}

// The baseline most nearly in every explained match's epipolar plane.
Vec3 fitBaseline(const std::vector<Leftover>& m, const std::vector<int>& in, const Vec3& w) {
  Mat3 A = Mat3::Zero();
  for (int k : in) {
    Vec3 n = (m[k].r - w.cross(m[k].b)).cross(m[k].b);
    A += n * n.transpose();
  }
  Eigen::SelfAdjointEigenSolver<Mat3> es(A);
  return es.eigenvectors().col(0).normalized();
}

// The rotation correction that best puts the explained matches on t's epipolar
// lines. Rotation and a sideways baseline look much alike over a small overlap,
// so it is damped: it only takes up what the baseline cannot.
Vec3 fitRotation(const std::vector<Leftover>& m, const std::vector<int>& in, const Vec3& t, double damping) {
  Mat3 A = damping * Mat3::Identity();
  Vec3 y = Vec3::Zero();
  for (int k : in) {
    Vec3 e = m[k].b.cross(t);
    double ne = e.norm();
    if (ne < 1e-6) continue;
    e /= ne;
    // (r - w × b)·e = r·e - w·(b × e)
    Vec3 g = m[k].b.cross(e);
    A += g * g.transpose();
    y += g * m[k].r.dot(e);
  }
  return A.ldlt().solve(y);
}

// Signed motion along the epipolar line.
double along(const Leftover& m, const Model& M) {
  Vec3 d = M.t - M.t.dot(m.b) * m.b;
  double nd = d.norm();
  if (nd < 1e-9) return 0;
  return leftover(m, M).dot(d / nd);
}

}  // namespace

ParallaxEstimate measureParallax(const std::vector<Vec3>& a, const std::vector<Vec3>& b, const Mat3& R_ba,
                                 double thr, double maxDisparity, uint64_t seed) {
  ParallaxEstimate est;
  const double cosMax = std::cos(maxDisparity);
  std::vector<Leftover> m;
  std::vector<int> moving;  // the ones the reference rotation clearly does not explain
  for (size_t k = 0; k < a.size() && k < b.size(); ++k) {
    Vec3 p = (R_ba * a[k]).normalized();
    Vec3 q = b[k].normalized();
    double c = p.dot(q);
    if (c < cosMax) continue;
    Vec3 r = p - c * q;
    if (r.norm() > 2 * thr) moving.push_back((int)m.size());
    m.push_back({q, r});
  }
  est.matches = (int)m.size();
  if (moving.size() < 8) return est;

  // RANSAC on the baseline from two moving matches, scored by the moving matches
  // it explains (still ones are explained by any baseline).
  std::mt19937_64 rng(seed);
  std::uniform_int_distribution<int> pick(0, (int)moving.size() - 1);
  auto scoreMoving = [&](const Model& M, double th) {
    int s = 0;
    for (int k : moving) {
      double d = offLine(m[k], M);
      if (d >= 0 && d < th) ++s;
    }
    return s;
  };
  Model best;
  int bestScore = -1;
  for (int it = 0; it < 500; ++it) {
    int i = moving[pick(rng)], j = moving[pick(rng)];
    if (i == j) continue;
    Vec3 ni = m[i].r.cross(m[i].b), nj = m[j].r.cross(m[j].b);
    Vec3 t = ni.cross(nj);
    if (t.norm() < 1e-9 * ni.norm() * nj.norm()) continue;
    Model M;
    M.t = t.normalized();
    int s = scoreMoving(M, 2 * thr);
    if (s > bestScore) {
      bestScore = s;
      best = M;
    }
  }
  if (bestScore < 8) return est;
  // Refine the baseline and a small rotation correction together on what they
  // explain, tightening to the match noise.
  const double damping = 0.05 * std::max<size_t>(m.size(), 1);
  for (int pass = 0; pass < 4; ++pass) {
    auto in = explained(m, best, pass < 2 ? 2 * thr : thr);
    if (in.size() < 8) return est;
    Model M = best;
    M.w = fitRotation(m, in, best.t, damping);
    M.t = fitBaseline(m, in, M.w);
    best = M;
  }
  auto in = explained(m, best, thr);
  if (in.size() < 8) return est;

  // Parallax is smooth across the image: near things are near their neighbours.
  // A wrong match lands on an epipolar line now and then, but its motion is its
  // own; keep the matches whose neighbours moved about as far.
  std::vector<double> s(in.size());
  for (size_t i = 0; i < in.size(); ++i) s[i] = along(m[in[i]], best);
  const double nearRad = 0.08;  // about 4.6 degrees
  std::vector<double> kept;
  for (size_t i = 0; i < in.size(); ++i) {
    std::vector<std::pair<double, double>> nb;  // (distance, motion)
    for (size_t j = 0; j < in.size(); ++j) {
      if (j == i) continue;
      double d = angleBetween(m[in[i]].b, m[in[j]].b);
      if (d < nearRad) nb.push_back({d, s[j]});
    }
    if (nb.size() < 2) continue;
    std::sort(nb.begin(), nb.end());
    if (nb.size() > 6) nb.resize(6);
    std::vector<double> v;
    for (auto& [d, x] : nb) v.push_back(x);
    double med = pct(v, 0.5);
    if (std::abs(s[i] - med) < 3 * thr + 0.25 * std::abs(med)) kept.push_back(s[i]);
  }
  if (kept.size() < 8) return est;
  double mid = pct(kept, 0.5);
  int off = 0;
  for (double x : kept) off += std::abs(x - mid) > 3 * thr;
  est.moving = off;
  est.magnitudeRad = pct(kept, 0.95) - pct(kept, 0.05);
  est.baseline = best.t;
  return est;
}

}  // namespace os
