// Parallax correction ("deghosting"). A handheld phone turns about the wrist or
// the body, not about its lens, so near things shift against far ones between
// shots and no rotation lines both up: seams show steps and doubled edges.
// After the seams are chosen, optical flow between every two overlapping frames
// (on the small seam canvas) says how far apart their contents still are, and
// each frame gets a smooth displacement that moves it towards what the output
// shows there: at a seam both frames move halfway and meet; inside a frame's
// own region it stays where it is. The full-resolution warp then samples each
// frame through its displacement (WarpParams::shift).
#pragma once

#include <opencv2/core.hpp>
#include <vector>

#include "warp.h"

namespace os {

struct DeghostStats {
  int pairs = 0;          // overlapping pairs whose flow was measured
  double meanFlowPx = 0;  // mean |flow| over the overlaps, canvas pixels
  double p95FlowPx = 0;   // 95th percentile of |flow|
  double maxShiftPx = 0;  // largest displacement given to a frame
};

// frames: warps on canvas c with masks (as findSeams got them); labels: findSeams'
// result for them (indices into frames). Returns one displacement field per frame
// over its footprint on c (CV_32FC2, canvas pixels; empty if it has no overlaps).
// hq (high quality): flow over repeating texture moved to the repeat its
// unambiguous surroundings agree with; untrusted flow filled from the nearest
// trusted at a few scales; and half the flow held at each seam and spread across
// the whole frame (Laplace) instead of ramped over a few degrees around the seam.
std::vector<cv::Mat> deghostFields(const std::vector<const Warped*>& frames, const Canvas& c,
                                   const cv::Mat& labels, DeghostStats* stats = nullptr, bool hq = false);

// Correspondences from optical flow between overlapping frames on canvas c: for
// frames a < b, canvas points of a's content and where the same content lies in
// b, where the flow is trusted (> minConf), thinned to about maxPerPair. For
// aligning frames that features could not tie together.
struct FlowMatches {
  int a = 0, b = 0;  // indices into frames
  std::vector<std::pair<cv::Point2f, cv::Point2f>> pts;
};
std::vector<FlowMatches> flowCorrespondences(const std::vector<const Warped*>& frames, const Canvas& c,
                                             double minConf = 0.5, int maxPerPair = 200);

}  // namespace os
