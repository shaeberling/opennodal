#include "stitcher.h"

namespace os {
int stitchSession(const std::string&, const std::string&, const os_stitch_options&, const ProgressFn&,
                  std::string& report) {
  report = "{\"ok\":false,\"error\":\"not implemented yet\"}";
  return OS_ERR_INTERNAL;
}
}  // namespace os
