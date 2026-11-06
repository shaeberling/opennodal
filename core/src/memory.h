// Resident memory of this process, for the report and the memory budget.
#pragma once

#include <cstddef>

namespace os {
size_t residentBytes();      // current
size_t peakResidentBytes();  // high-water mark since process start
size_t heapInUseBytes();     // live malloc bytes (Apple only; 0 elsewhere)
}  // namespace os
