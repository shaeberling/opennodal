// Seam finding on a low-resolution canvas: an initial "most interior frame
// wins" (Voronoi on distance-to-border) labelling, then graph-cut refinement
// of every boundary between two frames, where the cut prefers pixels the two
// frames agree on (colour + gradient), so seams route around moving people
// and parallax. Wraps at +-180 deg on equirectangular canvases.
#pragma once

#include <vector>

#include "warp.h"

namespace os {

constexpr uint16_t kNoLabel = 0xFFFF;

// frames: low-res warps with edgeDist, already photometrically corrected.
// Returns a CV_16U label map of the canvas size.
cv::Mat findSeams(const std::vector<const Warped*>& frames, const Canvas& c, bool graphCut,
                  int bandPx = 0);

}  // namespace os
