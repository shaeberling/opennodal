#include "bundle.h"

#include <Eigen/Cholesky>
#include <Eigen/Dense>
#include <algorithm>
#include <cmath>

namespace os {

namespace {

struct Layout {
  int nFrames = 0;
  int iF = -1, iK1 = -1, iK2 = -1, iC = -1, iS = -1, iPP = -1;
  int n = 0;
};

struct Problem {
  std::vector<RegFrame>& frames;
  std::vector<PairMatch>& pairs;
  const BundleOptions& opt;
  double f0;
  Layout L;

  double cx0 = 0, cy0 = 0;  // principal point prior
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
    if (opt.refineFrameFocal) {
      L.iS = n;
      n += L.nFrames;
    }
    if (opt.refinePrincipalPoint) {
      L.iPP = n;
      n += 2;
    }
    L.n = n;
  }

  double cauchy(double s2) const {
    double c2 = opt.cauchyPx * opt.cauchyPx;
    return c2 * std::log1p(s2 / c2);
  }

  // Cost and (optionally) normal equations at the given state.
  double evaluate(const Intrinsics& K, const Mat3& C, const std::vector<double>& sc, Eigen::MatrixXd* H,
                  Eigen::VectorXd* g) const {
    if (H) {
      H->setZero(L.n, L.n);
      g->setZero(L.n);
    }
    const double c2 = opt.cauchyPx * opt.cauchyPx;
    double cost = 0;
    const double eps = 1e-6;
    for (const PairMatch& pm : pairs) {
      const RegFrame& A = frames[pm.i];
      const RegFrame& B = frames[pm.j];
      Intrinsics Ka = K, Kb = K;
      Ka.f = K.f * sc[pm.i];
      Kb.f = K.f * sc[pm.j];
      // Perturbed copies for the numeric intrinsics Jacobian.
      Intrinsics Kaf = Ka, Kbf = Kb, Ka1 = Ka, Kb1 = Kb, Ka2 = Ka, Kb2 = Kb;
      Intrinsics Kax = Ka, Kbx = Kb, Kay = Ka, Kby = Kb;
      const double ppStep = 1e-3;  // pixels; principal point parameterised in units of f0/1000
      Kax.cx += ppStep * f0 / 1000;
      Kbx.cx += ppStep * f0 / 1000;
      Kay.cy += ppStep * f0 / 1000;
      Kby.cy += ppStep * f0 / 1000;
      Kaf.f *= 1 + eps;
      Kbf.f *= 1 + eps;
      Ka1.k1 += eps;
      Kb1.k1 += eps;
      Ka2.k2 += eps;
      Kb2.k2 += eps;
      for (auto [ka, kb] : pm.inliers) {
        const Vec2& pa = A.pts[ka];
        const Vec2& pb = B.pts[kb];
        Vec3 ua = Ka.unproject(pa.x(), pa.y()), ub = Kb.unproject(pb.x(), pb.y());
        Vec3 wa = A.R * ua, wb = B.R * ub;
        Vec3 r = f0 * (wa - wb);
        double s2 = r.squaredNorm();
        cost += cauchy(s2);
        if (!H) continue;
        double w = 1.0 / (1.0 + s2 / c2);
        // Columns: dA(3) dB(3) [f k1 k2] [sA sB] [cx cy]
        Eigen::Matrix<double, 3, 13> Jl = Eigen::Matrix<double, 3, 13>::Zero();
        Jl.block<3, 3>(0, 0) = -f0 * skew(wa);
        Jl.block<3, 3>(0, 3) = f0 * skew(wb);
        int nl = 6;
        int cols[13] = {3 * pm.i, 3 * pm.i + 1, 3 * pm.i + 2, 3 * pm.j, 3 * pm.j + 1, 3 * pm.j + 2, -1, -1, -1, -1, -1, -1, -1};
        Vec3 dfa = (Kaf.unproject(pa.x(), pa.y()) - ua) / eps;  // d ua / d(log f_a)
        Vec3 dfb = (Kbf.unproject(pb.x(), pb.y()) - ub) / eps;
        if (L.iF >= 0) {
          // Parameterised as f / f0: d(log f) = d(f/f0) * f0 / f.
          double k = f0 / K.f;
          Jl.col(nl) = f0 * k * (A.R * dfa - B.R * dfb);
          cols[nl++] = L.iF;
        }
        if (L.iK1 >= 0) {
          Jl.col(nl) = f0 * (A.R * (Ka1.unproject(pa.x(), pa.y()) - ua) - B.R * (Kb1.unproject(pb.x(), pb.y()) - ub)) / eps;
          cols[nl++] = L.iK1;
          Jl.col(nl) = f0 * (A.R * (Ka2.unproject(pa.x(), pa.y()) - ua) - B.R * (Kb2.unproject(pb.x(), pb.y()) - ub)) / eps;
          cols[nl++] = L.iK2;
        }
        if (L.iS >= 0) {
          // d(log f_a) = d s_a / s_a.
          Jl.col(nl) = f0 * (A.R * dfa) / sc[pm.i];
          cols[nl++] = L.iS + pm.i;
          Jl.col(nl) = -f0 * (B.R * dfb) / sc[pm.j];
          cols[nl++] = L.iS + pm.j;
        }
        if (L.iPP >= 0) {
          Jl.col(nl) = f0 * (A.R * (Kax.unproject(pa.x(), pa.y()) - ua) - B.R * (Kbx.unproject(pb.x(), pb.y()) - ub)) / ppStep;
          cols[nl++] = L.iPP;
          Jl.col(nl) = f0 * (A.R * (Kay.unproject(pa.x(), pa.y()) - ua) - B.R * (Kby.unproject(pb.x(), pb.y()) - ub)) / ppStep;
          cols[nl++] = L.iPP + 1;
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
    }
    if (opt.tiltPrior) {
      const double ts = 1.0 / opt.tiltSigmaRad;
      const Vec3 down(0, 0, -1);
      for (int i = 0; i < L.nFrames; ++i) {
        Vec3 w = frames[i].R * frames[i].downCam;
        Vec3 e = (w - down) * ts;
        cost += e.squaredNorm();
        if (!H) continue;
        Mat3 Ji = -skew(w) * ts;
        H->block<3, 3>(3 * i, 3 * i) += Ji.transpose() * Ji;
        g->segment<3>(3 * i) += Ji.transpose() * e;
      }
      std::vector<int> count(L.nFrames, 0);
      for (const PairMatch& pm : pairs) count[pm.i] += (int)pm.inliers.size(), count[pm.j] += (int)pm.inliers.size();
      for (int i = 0; i < L.nFrames; ++i) {
        if (i >= (int)opt.tiltLimited.size() || !opt.tiltLimited[i]) continue;
        const Vec3 w = frames[i].R * frames[i].downCam;
        const double off = (w - opt.tiltDown).norm(), over = off - opt.tiltLimitRad;
        if (over <= 0) continue;
        const double weight = f0 * std::sqrt((double)std::max(1, count[i]));
        cost += weight * weight * over * over;
        if (!H) continue;
        const Eigen::RowVector3d J = -weight * ((w - opt.tiltDown) / off).transpose() * skew(w);
        H->block<3, 3>(3 * i, 3 * i) += J.transpose() * J;
        g->segment<3>(3 * i) += J.transpose() * (weight * over);
      }
    }
    for (size_t k = 0; k < opt.sequence.size(); ++k) {
      auto [a, b] = opt.sequence[k];
      const double rs = 1.0 / (k < opt.sequenceSigmaRad.size() ? opt.sequenceSigmaRad[k] : opt.imuRelSigmaRad);
      const Mat3 M = C.transpose() * frames[a].R_imu.transpose() * frames[b].R_imu * C;
      const Mat3 Rab = frames[a].R.transpose() * frames[b].R;
      Vec3 e = logSO3(M.transpose() * Rab) * rs;
      cost += e.squaredNorm();
      if (!H) continue;
      Mat3 Jb = M.transpose() * frames[a].R.transpose() * rs;
      Mat3 Ja = -Jb;
      H->block<3, 3>(3 * a, 3 * a) += Ja.transpose() * Ja;
      H->block<3, 3>(3 * b, 3 * b) += Jb.transpose() * Jb;
      H->block<3, 3>(3 * a, 3 * b) += Ja.transpose() * Jb;
      H->block<3, 3>(3 * b, 3 * a) += Jb.transpose() * Ja;
      g->segment<3>(3 * a) += Ja.transpose() * e;
      g->segment<3>(3 * b) += Jb.transpose() * e;
    }
    if (!opt.useImuPrior && opt.gaugeFrame >= 0 && opt.gaugeFrame < L.nFrames && H) {
      // Gauge: hold one frame still.
      for (int k = 0; k < 3; ++k) (*H)(3 * opt.gaugeFrame + k, 3 * opt.gaugeFrame + k) += 1e12;
    }
    if (L.iS >= 0) {
      const double sw = 1.0 / opt.frameFocalSigma;
      for (int i = 0; i < L.nFrames; ++i) {
        double e = (sc[i] - 1.0) * sw;
        cost += e * e;
        if (H) {
          (*H)(L.iS + i, L.iS + i) += sw * sw;
          (*g)(L.iS + i) += sw * e;
        }
      }
    }
    if (L.iPP >= 0) {
      const double pw = 1.0 / 20.0;  // sigma: 2 % of the focal length
      double ex = (K.cx - cx0) / (f0 / 1000) * pw, ey = (K.cy - cy0) / (f0 / 1000) * pw;
      cost += ex * ex + ey * ey;
      if (H) {
        (*H)(L.iPP, L.iPP) += pw * pw;
        (*H)(L.iPP + 1, L.iPP + 1) += pw * pw;
        (*g)(L.iPP) += pw * ex;
        (*g)(L.iPP + 1) += pw * ey;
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
  P.cx0 = K.cx;
  P.cy0 = K.cy;
  Mat3 C = Mat3::Identity();
  std::vector<double> sc(frames.size());
  for (size_t i = 0; i < frames.size(); ++i) sc[i] = frames[i].focalScale;
  Eigen::MatrixXd H;
  Eigen::VectorXd g;
  double cost = P.evaluate(K, C, sc, &H, &g);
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
    if (P.L.iPP >= 0) {
      Kn.cx = K.cx + dx(P.L.iPP) * f0 / 1000;
      Kn.cy = K.cy + dx(P.L.iPP + 1) * f0 / 1000;
    }
    Mat3 Cn = C;
    if (P.L.iC >= 0) Cn = C * expSO3(dx.segment<3>(P.L.iC));
    std::vector<double> scn = sc;
    if (P.L.iS >= 0)
      for (size_t i = 0; i < frames.size(); ++i) scn[i] = std::clamp(sc[i] + dx(P.L.iS + i), 0.8, 1.25);
    double ncost = P.evaluate(Kn, Cn, scn, nullptr, nullptr);
    if (ncost < cost && Kn.f > 0.2 * f0) {
      double rel = (cost - ncost) / std::max(cost, 1e-12);
      K = Kn;
      C = Cn;
      sc = scn;
      cost = P.evaluate(K, C, sc, &H, &g);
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
  for (size_t i = 0; i < frames.size(); ++i) frames[i].focalScale = sc[i];

  // Per-frame angular residuals.
  std::vector<double> sum(frames.size(), 0);
  res.frameMatches.assign(frames.size(), 0);
  for (const PairMatch& pm : pairs) {
    Intrinsics Ka = K, Kb = K;
    Ka.f *= sc[pm.i];
    Kb.f *= sc[pm.j];
    for (auto [ka, kb] : pm.inliers) {
      Vec3 wa = frames[pm.i].R * Ka.unproject(frames[pm.i].pts[ka].x(), frames[pm.i].pts[ka].y());
      Vec3 wb = frames[pm.j].R * Kb.unproject(frames[pm.j].pts[kb].x(), frames[pm.j].pts[kb].y());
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
