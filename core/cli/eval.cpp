// opensphere eval: scores a stitched synthetic session against its source.
#include <cstdio>
#include <fstream>
#include <json.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>
#include <string>

#include <Eigen/Dense>

#include "geometry.h"
#include "session.h"
#include "warp.h"

using namespace os;
using nlohmann::json;

static double ssim(const cv::Mat& a, const cv::Mat& b, const cv::Mat& mask) {
  const double C1 = 6.5025, C2 = 58.5225;
  cv::Mat I1, I2;
  a.convertTo(I1, CV_32F);
  b.convertTo(I2, CV_32F);
  cv::Mat mu1, mu2, s11, s22, s12;
  cv::GaussianBlur(I1, mu1, {11, 11}, 1.5);
  cv::GaussianBlur(I2, mu2, {11, 11}, 1.5);
  cv::GaussianBlur(I1.mul(I1), s11, {11, 11}, 1.5);
  cv::GaussianBlur(I2.mul(I2), s22, {11, 11}, 1.5);
  cv::GaussianBlur(I1.mul(I2), s12, {11, 11}, 1.5);
  cv::Mat m1m1 = mu1.mul(mu1), m2m2 = mu2.mul(mu2), m1m2 = mu1.mul(mu2);
  s11 -= m1m1;
  s22 -= m2m2;
  s12 -= m1m2;
  cv::Mat num = (2 * m1m2 + C1).mul(2 * s12 + C2), den = (m1m1 + m2m2 + C1).mul(s11 + s22 + C2);
  cv::Mat map = num / den;
  return cv::mean(map, mask)[0];
}

// Renders the source panorama into the stitched output's frame, given output_from_source.
static cv::Mat resampleSource(const cv::Mat& src, const Mat3& A, int W, int H) {
  Canvas out = Canvas::equirect(W), in = Canvas::equirect(src.cols);
  cv::Mat mx(H, W, CV_32F), my(H, W, CV_32F);
  for (int y = 0; y < H; ++y)
    for (int x = 0; x < W; ++x) {
      double sx, sy;
      in.pix(A.transpose() * out.dir(x, y), sx, sy);
      mx.at<float>(y, x) = (float)sx;
      my.at<float>(y, x) = (float)sy;
    }
  cv::Mat r;
  cv::remap(src, r, mx, my, cv::INTER_AREA == 0 ? cv::INTER_LINEAR : cv::INTER_LINEAR, cv::BORDER_WRAP);
  return r;
}

int cmdEval(int argc, char** argv) {
  if (argc < 2) {
    fprintf(stderr, "usage: opensphere eval <session_dir> <report.json> [--pano out.jpg --source equirect]\n");
    return 2;
  }
  std::string pano, source;
  for (int i = 2; i + 1 < argc; ++i) {
    std::string a = argv[i];
    if (a == "--pano") pano = argv[++i];
    else if (a == "--source") source = argv[++i];
  }
  Session s;
  std::string err;
  if (!loadSession(argv[0], s, err)) {
    fprintf(stderr, "%s\n", err.c_str());
    return 1;
  }
  std::ifstream rf(argv[1]);
  json rep = json::parse(rf);
  if (!rep.value("ok", false)) {
    fprintf(stderr, "stitch failed: %s\n", rep.value("error", "?").c_str());
    return 1;
  }
  // output_from_source: best rotation A with R_out_i ≈ A R_gt_i.
  Mat3 M = Mat3::Zero();
  const auto& fr = rep["frames"];
  for (size_t i = 0; i < s.frames.size(); ++i) {
    auto q = fr[i]["q"];
    Mat3 Ro = worldFromCamera(Quat(q[0], q[1], q[2], q[3]));
    M += Ro * worldFromCamera(s.frames[i].q_gt).transpose();
  }
  Eigen::JacobiSVD<Mat3> svd(M, Eigen::ComputeFullU | Eigen::ComputeFullV);
  Mat3 D = Mat3::Identity();
  D(2, 2) = (svd.matrixU() * svd.matrixV().transpose()).determinant() < 0 ? -1 : 1;
  Mat3 A = svd.matrixU() * D * svd.matrixV().transpose();
  json res;
  if (rep.contains("ground_truth")) res["rotation"] = rep["ground_truth"];
  res["focal_px"] = {{"estimated", rep["intrinsics"]["focal_px"]}, {"session", s.focal_px}};
  if (!pano.empty() && !source.empty()) {
    cv::Mat out = cv::imread(pano, cv::IMREAD_COLOR), src = cv::imread(source, cv::IMREAD_COLOR);
    if (out.empty() || src.empty()) {
      fprintf(stderr, "cannot read images\n");
      return 1;
    }
    int W = rep["output"]["width"], H = rep["output"]["height"];
    int left = rep["output"]["cropped_left"], top = rep["output"]["cropped_top"];
    cv::Mat full(H, W, CV_8UC3, cv::Scalar::all(0)), mask(H, W, CV_8U, cv::Scalar(0));
    out.copyTo(full(cv::Rect(left, top, out.cols, out.rows)));
    mask(cv::Rect(left, top, out.cols, out.rows)).setTo(255);
    // Compare at 2048 wide, inside +-75 deg latitude (the caps are judged by eye).
    const int Wc = 2048, Hc = 1024;
    cv::Mat a, m;
    cv::resize(full, a, {Wc, Hc}, 0, 0, cv::INTER_AREA);
    cv::resize(mask, m, {Wc, Hc}, 0, 0, cv::INTER_NEAREST);
    cv::Mat srcSmall;
    cv::resize(src, srcSmall, {std::min(src.cols, 4096), std::min(src.cols, 4096) / 2}, 0, 0, cv::INTER_AREA);
    cv::Mat b = resampleSource(srcSmall, A, Wc, Hc);
    // Refine the global alignment against the image itself: the rotations alone
    // carry sub-pixel gauge offsets (e.g. from the principal point), and PSNR is
    // about the stitch, not the gauge. Shifts along the horizon give yaw (mean
    // dx) and tilt (dy varying as a sinusoid of longitude).
    for (int iter = 0; iter < 2; ++iter) {
      cv::Mat ga0, gb0;
      cv::cvtColor(a, ga0, cv::COLOR_BGR2GRAY);
      cv::cvtColor(b, gb0, cv::COLOR_BGR2GRAY);
      ga0.convertTo(ga0, CV_32F);
      gb0.convertTo(gb0, CV_32F);
      const int P = 128, n = 16;
      double sdx = 0, sw = 0;
      Eigen::Matrix2d M2 = Eigen::Matrix2d::Zero();
      Eigen::Vector2d v2 = Eigen::Vector2d::Zero();
      for (int k = 0; k < n; ++k) {
        int cx = (int)((k + 0.5) * Wc / n);
        if (cx - P / 2 < 0 || cx + P / 2 > Wc) continue;
        cv::Rect r(cx - P / 2, Hc / 2 - P / 2, P, P);
        if (cv::countNonZero(m(r)) < P * P) continue;
        double resp;
        cv::Point2d sh = cv::phaseCorrelate(gb0(r), ga0(r), cv::noArray(), &resp);
        if (resp < 0.3) continue;
        double lon = (cx + 0.5) / Wc * 2 * kPi - kPi;
        sdx += sh.x * resp;
        sw += resp;
        Eigen::Vector2d basis(std::sin(lon), std::cos(lon));
        M2 += resp * basis * basis.transpose();
        v2 += resp * basis * sh.y;
      }
      if (sw <= 0) break;
      double yawPx = sdx / sw;
      Eigen::Vector2d tilt = M2.determinant() > 1e-9 ? Eigen::Vector2d(M2.inverse() * v2) : Eigen::Vector2d(0, 0);
      double radPerPx = 2 * kPi / Wc;
      // Positive dx means the stitch sits right of the source: rotate the source with it.
      Mat3 corr = Eigen::AngleAxisd(-yawPx * radPerPx, Vec3::UnitZ()).toRotationMatrix() *
                  Eigen::AngleAxisd(tilt(0) * radPerPx, Vec3::UnitY()).toRotationMatrix() *
                  Eigen::AngleAxisd(-tilt(1) * radPerPx, Vec3::UnitX()).toRotationMatrix();
      A = corr * A;
      b = resampleSource(srcSmall, A, Wc, Hc);
      res["alignment_refine_px"] = {yawPx, tilt(0), tilt(1)};
    }
    int band = (int)(Hc * 15.0 / 180.0);
    m.rowRange(0, band).setTo(0);
    m.rowRange(Hc - band, Hc).setTo(0);
    cv::Mat ga, gb;
    cv::cvtColor(a, ga, cv::COLOR_BGR2GRAY);
    cv::cvtColor(b, gb, cv::COLOR_BGR2GRAY);
    cv::Mat diff;
    cv::absdiff(ga, gb, diff);
    diff.convertTo(diff, CV_32F);
    double mse = cv::mean(diff.mul(diff), m)[0];
    res["psnr_db"] = 10 * std::log10(255.0 * 255.0 / std::max(mse, 1e-9));
    res["ssim"] = ssim(ga, gb, m);
    cv::Mat vis;
    cv::hconcat(a, b, vis);
    cv::imwrite(pano + ".eval.jpg", vis);
  }
  printf("%s\n", res.dump(1).c_str());
  return 0;
}
