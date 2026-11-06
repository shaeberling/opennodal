#include "memory.h"

#include <sys/resource.h>
#include <cstdlib>

#if defined(__APPLE__)
#include <mach/mach.h>
#include <malloc/malloc.h>
#else
#include <cstdio>
#include <unistd.h>
#endif

namespace os {

size_t residentBytes() {
#if defined(__APPLE__)
  if (getenv("OS_MEMTRACE")) malloc_zone_pressure_relief(nullptr, 0);
  mach_task_basic_info info;
  mach_msg_type_number_t count = MACH_TASK_BASIC_INFO_COUNT;
  if (task_info(mach_task_self(), MACH_TASK_BASIC_INFO, (task_info_t)&info, &count) != KERN_SUCCESS) return 0;
  return info.resident_size;
#else
  long pages = 0, rss = 0;
  FILE* f = std::fopen("/proc/self/statm", "r");
  if (!f) return 0;
  if (std::fscanf(f, "%ld %ld", &pages, &rss) != 2) rss = 0;
  std::fclose(f);
  return (size_t)rss * (size_t)sysconf(_SC_PAGESIZE);
#endif
}

size_t heapInUseBytes() {
#if defined(__APPLE__)
  malloc_statistics_t st{};
  malloc_zone_statistics(nullptr, &st);
  return st.size_in_use;
#else
  return 0;
#endif
}

size_t peakResidentBytes() {
  rusage u{};
  getrusage(RUSAGE_SELF, &u);
#if defined(__APPLE__)
  return (size_t)u.ru_maxrss;
#else
  return (size_t)u.ru_maxrss * 1024;
#endif
}

}  // namespace os
