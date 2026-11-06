#include "bundle.h"

#include <Eigen/Cholesky>
#include <Eigen/Dense>
#include <cmath>

namespace os {

namespace {

struct Layout {
  int nFrames = 0;
  int iF = -1, iK1 = -1, iK2 = -1, iC = -1;
  int n = 0;
};

struct Problem {
  std::vector<RegFrame>& frames;
  std::vector<PairMatch>& pairs;
  const BundleOptions& opt;
  double f0;
  Layout L;

  Problem(std::vector<RegFrame>& fr, std::vector<PairMatch>& pr, const BundleOptions& o, double f)
      : frames(fr), pairs(pr), opt(o), f0(f) {
    L.nFrames = (int)frames.size();
    int n = 3 * L.nFrames;
    if (opt.refineFocal) L.iF = n++;
    if (opt.refineDistortion) {
      L.iK1 = n++;
      L.iK2 = n++;
    }
    if (opt.useImuPrior && opt.refineExtrinsic) {
      L.iC = n;
      n += 3;
    }
    L.n = n;
  }

  double cauchy(double s2) const {
    double c2 = opt.cauchyPx * opt.cauchyPx;
    return c2 * std::log1p(s2 / c2);
  }

  // Cost and (optionally) normal equations at the given state.
  double evaluate(const Intrinsics& K, const Mat3& C, Eigen::MatrixXd* H, Eigen::VectorXd* g) const {
    if (H) {
      H->setZero(L.n, L.n);
      g->setZero(L.n);
    }
    const double c2 = opt.cauchyPx * opt.cauchyPx;
    double cost = 0;
    const double eps = 1e-6;
    Intrinsics Kf = K, Kk1 = K, Kk2 = K;
    Kf.f = K.f * (1 + eps);
    Kk1.k1 = K.k1 + eps;
    Kk2.k2 = K.k2 + eps;

    std::vector<int> idx;
    Eigen::Matrix<double, 3, Eigen::Dynamic> J;
    for (const PairMatch& pm : pairs) {
      const RegFrame& A = frames[pm.i];
      const RegFrame& B = frames[pm.j];
      for (auto [ka, kb] : pm.inliers) {
        const Vec2& pa = A.pts[ka];
        const Vec2& pb = B.pts[kb];
        Vec3 ua = K.unproject(pa.x(), pa.y()), ub = K.unproject(pb.x(), pb.y());
        Vec3 wa = A.R * ua, wb = B.R * ub;
        Vec3 r = f0 * (wa - wb);
        double s2 = r.squaredNorm();
        cost += cauchy(s2);
        if (!H) continue;
        double w = 1.0 / (1.0 + s2 / c2);
        // Columns: dA(3) dB(3) [f k1 k2]
        Eigen::Matrix<double, 3, 9> Jl = Eigen::Matrix<double, 3, 9>::Zero();
        Jl.block<3, 3>(0, 0) = -f0 * skew(wa);
        Jl.block<3, 3>(0, 3) = f0 * skew(wb);
        int nl = 6;
        int cols[9] = {3 * pm.i, 3 * pm.i + 1, 3 * pm.i + 2, 3 * pm.j, 3 * pm.j + 1, 3 * pm.j + 2, -1, -1, -1};
        auto dInt = [&](const Intrinsics& Kp, double step) {
          Vec3 dua = (Kp.unproject(pa.x(), pa.y()) - ua) / step;
          Vec3 dub = (Kp.unproject(pb.x(), pb.y()) - ub) / step;
          return Vec3(f0 * (A.R * dua - B.R * dub));
        };
        if (L.iF >= 0) {
          // Parameterised as f / f0, so the step in that unit is eps * K.f / f0.
          Jl.col(nl) = dInt(Kf, eps * K.f / f0);
          cols[nl++] = L.iF;
        }
        if (L.iK1 >= 0) {
          Jl.col(nl) = dInt(Kk1, eps);
          cols[nl++] = L.iK1;
          Jl.col(nl) = dInt(Kk2, eps);
          cols[nl++] = L.iK2;
        }
        for (int x = 0; x < nl; ++x) {
          (*g)(cols[x]) += w * Jl.col(x).dot(r);
          for (int y = 0; y < nl; ++y) (*H)(cols[x], cols[y]) += w * Jl.col(x).dot(Jl.col(y));
        }
      }
    }
    if (opt.useImuPrior) {
      const double is = 1.0 / opt.imuSigmaRad;
      for (int i = 0; i < L.nFrames; ++i) {
        Mat3 Aimu = frames[i].R_imu * C;
        Vec3 e = logSO3(Aimu.transpose() * frames[i].R) * is;
        cost += e.squaredNorm();
        if (!H) continue;
        Mat3 Ji = Aimu.transpose() * is;
        H->block<3, 3>(3 * i, 3 * i) += Ji.transpose() * Ji;
        g->segment<3>(3 * i) += Ji.transpose() * e;
        if (L.iC >= 0) {
          Mat3 Jc = -Mat3::Identity() * is;
          H->block<3, 3>(L.iC, L.iC) += Jc.transpose() * Jc;
          H->block<3, 3>(3 * i, L.iC) += Ji.transpose() * Jc;
          H->block<3, 3>(L.iC, 3 * i) += Jc.transpose() * Ji;
          g->segment<3>(L.iC) += Jc.transpose() * e;
        }
      }
    } else if (L.nFrames > 0) {
      // Gauge: hold frame 0 still.
      if (H) {
        for (int k = 0; k < 3; ++k) (*H)(k, k) += 1e12;
      }
    }
    // Keep distortion small unless the data asks for it.
    if (L.iK1 >= 0) {
      const double kw = 1.0 / 0.2;
      cost += (K.k1 * kw) * (K.k1 * kw) + (K.k2 * kw) * (K.k2 * kw);
      if (H) {
        (*H)(L.iK1, L.iK1) += kw * kw;
        (*H)(L.iK2, L.iK2) += kw * kw;
        (*g)(L.iK1) += kw * kw * K.k1;
        (*g)(L.iK2) += kw * kw * K.k2;
      }
    }
    return cost;
  }
};

}  // namespace

BundleResult bundleAdjust(std::vector<RegFrame>& frames, std::vector<PairMatch>& pairs, Intrinsics& K,
                          const BundleOptions& opt) {
  BundleResult res;
  const double f0 = K.f;
  Problem P(frames, pairs, opt, f0);
  Mat3 C = Mat3::Identity();
  Eigen::MatrixXd H;
  Eigen::VectorXd g;
  double cost = P.evaluate(K, C, &H, &g);
  res.initialCost = cost;
  double lambda = 1e-3;
  for (int it = 0; it < opt.maxIterations; ++it) {
    res.iterations = it + 1;
    Eigen::MatrixXd Hd = H;
    for (int k = 0; k < P.L.n; ++k) Hd(k, k) += lambda * std::max(H(k, k), 1e-6) + 1e-9;
    Eigen::VectorXd dx = Hd.ldlt().solve(-g);
    if (!dx.allFinite()) break;
    // Trial state.
    std::vector<Mat3> oldR(frames.size());
    for (size_t i = 0; i < frames.size(); ++i) {
      oldR[i] = frames[i].R;
      frames[i].R = expSO3(dx.segment<3>(3 * i)) * frames[i].R;
    }
    Intrinsics Kn = K;
    if (P.L.iF >= 0) Kn.f = K.f + dx(P.L.iF) * f0;
    if (P.L.iK1 >= 0) {
      Kn.k1 = K.k1 + dx(P.L.iK1);
      Kn.k2 = K.k2 + dx(P.L.iK2);
    }
    Mat3 Cn = C;
    if (P.L.iC >= 0) Cn = C * expSO3(dx.segment<3>(P.L.iC));
    double ncost = P.evaluate(Kn, Cn, nullptr, nullptr);
    if (ncost < cost && Kn.f > 0.2 * f0) {
      double rel = (cost - ncost) / std::max(cost, 1e-12);
      K = Kn;
      C = Cn;
      cost = P.evaluate(K, C, &H, &g);
      lambda = std::max(lambda / 3, 1e-9);
      if (rel < 1e-9 || dx.norm() < 1e-10) break;
    } else {
      for (size_t i = 0; i < frames.size(); ++i) frames[i].R = oldR[i];
      lambda *= 4;
      if (lambda > 1e8) break;
    }
  }
  res.finalCost = cost;
  res.extrinsic = C;

  // Per-frame angular residuals.
  std::vector<double> sum(frames.size(), 0);
  res.frameMatches.assign(frames.size(), 0);
  for (const PairMatch& pm : pairs) {
    for (auto [ka, kb] : pm.inliers) {
      Vec3 wa = frames[pm.i].R * K.unproject(frames[pm.i].pts[ka].x(), frames[pm.i].pts[ka].y());
      Vec3 wb = frames[pm.j].R * K.unproject(frames[pm.j].pts[kb].x(), frames[pm.j].pts[kb].y());
      double e2 = (wa - wb).squaredNorm();
      sum[pm.i] += e2;
      sum[pm.j] += e2;
      res.frameMatches[pm.i]++;
      res.frameMatches[pm.j]++;
    }
  }
  res.frameRmsRad.resize(frames.size());
  for (size_t i = 0; i < frames.size(); ++i)
    res.frameRmsRad[i] = res.frameMatches[i] ? std::sqrt(sum[i] / res.frameMatches[i]) : 0.0;
  return res;
}

}  // namespace os
