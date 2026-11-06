// Joint vignetting + per-frame, per-channel exposure gains from overlaps
// (Goldman's method with Brown-Lowe style gain compensation), in linear light.
#pragma once

#include <array>
#include <vector>

#include "warp.h"

namespace os {

struct PhotometricInput {
  const Warped* w;          // low-res warp with r2, uncorrected (gain 1, no vignetting)
  double priorLogGain = 0;  // log of the expected relative brightness (exposure x ISO), 0 if unknown
};

struct PhotometricResult {
  bool ok = false;
  double vig[3] = {0, 0, 0};             // V(r) = 1 + a r^2 + b r^4 + c r^6
  std::vector<std::array<double, 3>> correction;  // multiply observed linear values by this (BGR)
  int observations = 0;
  double rmsBefore = 0, rmsAfter = 0;    // log-domain residual on overlaps
};

PhotometricResult solvePhotometric(const std::vector<PhotometricInput>& frames, int canvasWidth,
                                   bool solveVignetting, double gainPriorSigma);

}  // namespace os
