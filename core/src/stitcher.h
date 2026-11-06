// The stitching pipeline, end to end.
#pragma once

#include <functional>
#include <string>

#include "opensphere/opensphere.h"

namespace os {

// Returns true to cancel.
using ProgressFn = std::function<bool(double fraction, const char* stage)>;

int stitchSession(const std::string& sessionDir, const std::string& outputPath,
                  const os_stitch_options& opts, const ProgressFn& progress, std::string& reportJson);

}  // namespace os
